package dev.graphharness.llm;

import dev.graphharness.kernel.GatewayAccounting;
import dev.graphharness.kernel.GatewayAccounting.Measurement;
import dev.graphharness.kernel.GatewayAccounting.ObservedQuota;
import dev.graphharness.turn.TurnLoop.Quota;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

@Component
final class LiteLlmClient {
    private static final Duration INFERENCE_TIMEOUT = Duration.ofSeconds(90);
    private static final long MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();

    private final GatewayAccounting accounting;

    LiteLlmClient(GatewayAccounting accounting) {
        this.accounting = accounting;
    }

    record Invocation(String requestId, String projectId, String runId, String agentId, String sessionId,
                      String connectionId, String model) {
        GatewayAccounting.Invocation entry() {
            return new GatewayAccounting.Invocation(requestId, projectId, runId, agentId, sessionId, connectionId, model);
        }
    }

    record Limits(int maxOutputTokens, String effort, Instant deadline) { }

    record Completion(JsonNode message, Long inputTokens, Long outputTokens, String reportedModel,
                      String providerRequestId, Long cachedInputTokens, List<Quota> quotas) {
        String text() {
            return message.path("content").stringValue("");
        }
    }

    Completion complete(ManagedLiteLlm.Endpoint endpoint, String model, ArrayNode messages, ArrayNode tools,
                        String toolChoice) {
        return complete(endpoint, model, messages, tools, toolChoice, null);
    }

    Completion complete(ManagedLiteLlm.Endpoint endpoint, String model, ArrayNode messages, ArrayNode tools,
                        String toolChoice, Limits limits) {
        return complete(endpoint, model, messages, tools, toolChoice, limits,
            new Invocation(UUID.randomUUID().toString(), null, null, null, null, model, model));
    }

    Completion complete(ManagedLiteLlm.Endpoint endpoint, String model, ArrayNode messages, ArrayNode tools,
                        String toolChoice, Limits limits, Invocation invocation) {
        Duration timeout = INFERENCE_TIMEOUT;
        var payload = json.createObjectNode().put("model", model).put("stream", false);
        if (limits != null) {
            var remaining = Duration.between(Instant.now(), limits.deadline());
            if (remaining.toMillis() < 1) {
                throw new LlmProblem(HttpStatus.GATEWAY_TIMEOUT, "deadline_before_dispatch", "Turn deadline elapsed.");
            }
            timeout = remaining.compareTo(timeout) < 0 ? remaining : timeout;
            payload.put("max_completion_tokens", limits.maxOutputTokens());
            if (limits.effort() != null) payload.put("reasoning_effort", limits.effort());
        }
        payload.set("messages", messages);
        if (tools != null) {
            payload.set("tools", tools);
        }
        if (toolChoice != null) {
            payload.put("tool_choice", toolChoice);
        }
        String body = payload.toString();
        var builder = request(endpoint, "chat/completions").timeout(timeout)
            .header("Content-Type", "application/json")
            .header("x-litellm-num-retries", "0");
        if (invocation.projectId() != null && !invocation.projectId().isBlank()
                && invocation.sessionId() != null && !invocation.sessionId().isBlank()) {
            var conversation = List.of(invocation.projectId(), invocation.sessionId());
            builder.header("x-litellm-session-id", fingerprint(json.writeValueAsString(conversation)));
        }
        var request = builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
        GatewayAccounting.Reservation reservation;
        try {
            reservation = accounting.reserve(invocation.entry(), fingerprint(body),
                limits == null ? null : limits.maxOutputTokens(), Instant.now());
        } catch (GatewayAccounting.Refusal refusal) {
            throw new LlmProblem(HttpStatus.CONFLICT, refusal.getMessage(), "Бюджет или состояние запроса не позволяют выполнить ход.");
        }
        if (limits != null && !Instant.now().isBefore(limits.deadline())) {
            var measured = new Measurement("deadline_exceeded", "not_sent", null, null, null, List.of());
            accounting.finish(reservation, measured);
            throw new LlmProblem(HttpStatus.GATEWAY_TIMEOUT, "deadline_before_dispatch", "Turn deadline elapsed.");
        }
        HttpResponse<String> wire;
        try {
            wire = send(request);
        } catch (LlmProblem failure) {
            var measured = new Measurement("outcome_unknown", "unknown", null, null, null, List.of());
            accounting.finish(reservation, measured);
            throw failure.withAccounting(measured);
        }

        var response = parsed(wire.body());
        var choice = response == null ? null : response.path("choices").path(0);
        var message = choice == null ? null : choice.path("message");
        String finishReason = choice == null ? "" : choice.path("finish_reason").stringValue("");
        int status = wire.statusCode();
        LlmProblem failure = null;
        String state = "reply";
        if (status < 200 || status >= 300) {
            failure = upstreamError(status, wire.body());
            state = failure.code();
        } else if (message == null || !"assistant".equals(message.path("role").stringValue(""))) {
            failure = malformed();
            state = "invalid_response";
        } else if ("length".equals(finishReason) || "content_filter".equals(finishReason)) {
            failure = rejected();
            state = "length".equals(finishReason) ? "output_limit" : "model_refusal";
        }
        var measured = measurement(state, response, wire.headers(), model);
        accounting.finish(reservation, measured);
        if (failure != null) throw failure.withAccounting(measured);
        return new Completion(message, measured.inputTokens(), measured.outputTokens(), measured.reportedModel(),
            measured.providerRequestId(), measured.cachedInputTokens(), measured.quotas());
    }

    private Measurement measurement(String state, JsonNode response, HttpHeaders headers, String proxyAlias) {
        Long input = null;
        Long cached = null;
        Long output = null;
        String actualModel = null;
        String providerId = null;
        if (response != null) {
            var usage = response.path("usage");
            input = tokenCount(usage.path("prompt_tokens"));
            output = tokenCount(usage.path("completion_tokens"));
            cached = tokenCount(usage.path("prompt_tokens_details").path("cached_tokens"));
            if (input != null && cached != null && cached > input) cached = null;
            actualModel = reported(response.path("model"));
            if (proxyAlias.equals(actualModel)) actualModel = null;
            providerId = reported(response.path("id"));
        }
        return new Measurement(state, "sent", input, cached, output, quotas(headers), actualModel, providerId);
    }

    private static List<ObservedQuota> quotas(HttpHeaders headers) {
        var observed = Instant.now();
        var quotas = new ArrayList<ObservedQuota>();
        for (String unit : List.of("requests", "tokens")) {
            var remaining = headers.firstValue("x-ratelimit-remaining-" + unit).orElse("");
            var window = headers.firstValue("x-ratelimit-window-" + unit).orElse("");
            var reset = headers.firstValue("x-ratelimit-reset-" + unit).orElse("");
            if (!remaining.matches("[0-9]{1,24}")) continue;
            if (!window.matches("[A-Za-z0-9_ .:-]{1,64}")) window = null;
            quotas.add(new ObservedQuota("connection", window, unit, new BigDecimal(remaining), observed, resetAt(reset, observed)));
        }
        return List.copyOf(quotas);
    }

    private static Instant resetAt(String reset, Instant observed) {
        try {
            return Instant.parse(reset);
        } catch (DateTimeParseException unknown) {
            if (!reset.matches("(?:[0-9]{1,6}(?:ms|[hms])){1,4}")) return null;
            var parts = java.util.regex.Pattern.compile("([0-9]+)(ms|[hms])").matcher(reset);
            Instant result = observed;
            while (parts.find()) {
                long count = Long.parseLong(parts.group(1));
                result = switch (parts.group(2)) {
                    case "h" -> result.plusSeconds(count * 3600);
                    case "m" -> result.plusSeconds(count * 60);
                    case "s" -> result.plusSeconds(count);
                    default -> result.plusMillis(count);
                };
            }
            return result;
        }
    }

    private static String fingerprint(String body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String reported(JsonNode value) {
        String text = value.stringValue("");
        return text.isBlank() || text.length() > 256 ? null : text;
    }

    @PreDestroy
    void close() {
        http.shutdownNow();
    }

    private static Long tokenCount(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0 ? node.longValue() : null;
    }

    private static HttpRequest.Builder request(ManagedLiteLlm.Endpoint endpoint, String path) {
        return HttpRequest.newBuilder(endpoint.baseUrl().resolve(path))
            .header("Authorization", "Bearer " + endpoint.key())
            .header("Accept", "application/json");
    }

    private HttpResponse<String> send(HttpRequest request) {
        var handler = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(), MAX_RESPONSE_BYTES);
        var pending = http.sendAsync(request, handler);
        HttpResponse<String> response;
        try {
            response = pending.get(request.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | TimeoutException exception) {
            pending.cancel(true);
            throw unavailable();
        }
        return response;
    }

    private JsonNode parsed(String body) {
        try {
            var result = json.readTree(body);
            return result != null && result.isObject() ? result : null;
        } catch (JacksonException invalid) {
            return null;
        }
    }

    private LlmProblem upstreamError(int status, String body) {
        if (status == 429) {
            return new LlmProblem(HttpStatus.TOO_MANY_REQUESTS, "provider_rate_limit",
                "Лимит подключения исчерпан или превышена частота запросов.");
        }
        if (status >= 500) {
            return new LlmProblem(HttpStatus.BAD_GATEWAY, "provider_unavailable", "Провайдер временно недоступен.");
        }
        if ((status == 400 || status == 403 || status == 404) && reportsMissingModel(status, body)) {
            return new LlmProblem(HttpStatus.BAD_GATEWAY, "model_unavailable", "Модель недоступна для этого подключения.");
        }
        if (status == 401 || status == 403) {
            return new LlmProblem(HttpStatus.BAD_GATEWAY, "provider_auth_failed", "Провайдер отклонил авторизацию. Проверь учётные данные подключения.");
        }
        return rejected();
    }

    private boolean reportsMissingModel(int status, String body) {
        try {
            var parsed = json.readTree(body);
            if (parsed == null) {
                return false;
            }
            var error = parsed.path("error");
            return "model".equals(error.path("param").stringValue(""))
                || "model_not_found".equals(error.path("code").stringValue(""))
                || "key_model_access_denied".equals(error.path("type").stringValue(""))
                || (status == 404 && "not_found_error".equals(error.path("type").stringValue("")))
                || (status == 400 && error.path("message").stringValue("").contains("Invalid model name passed in model="));
        } catch (JacksonException exception) {
            return false;
        }
    }

    private static LlmProblem rejected() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "provider_rejected",
            "LiteLLM отклонил запрос. Проверь подключение и модель.");
    }

    static LlmProblem malformed() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "provider_invalid_response", "LiteLLM вернул неполный ответ.");
    }

    private static LlmProblem unavailable() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "litellm_unavailable", "LiteLLM временно недоступен.");
    }
}
