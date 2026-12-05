package dev.graphharness.llm;

import jakarta.annotation.PreDestroy;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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

    record Completion(JsonNode message, Long inputTokens, Long outputTokens) {
        String text() {
            return message.path("content").stringValue("");
        }
    }

    Completion complete(ManagedLiteLlm.Endpoint endpoint, String model, ArrayNode messages, ArrayNode tools,
                        String toolChoice) {
        var payload = json.createObjectNode().put("model", model).put("stream", false);
        payload.set("messages", messages);
        if (tools != null) {
            payload.set("tools", tools);
        }
        if (toolChoice != null) {
            payload.put("tool_choice", toolChoice);
        }
        var request = request(endpoint, "chat/completions").timeout(INFERENCE_TIMEOUT)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
        var response = send(request);
        var choice = response.path("choices").path(0);
        var message = choice.path("message");
        if (!"assistant".equals(message.path("role").stringValue(""))) {
            throw malformed();
        }
        String finishReason = choice.path("finish_reason").stringValue("");
        if ("length".equals(finishReason) || "content_filter".equals(finishReason)) {
            throw rejected();
        }
        var usage = response.path("usage");
        return new Completion(message,
            tokenCount(usage.path("prompt_tokens")), tokenCount(usage.path("completion_tokens")));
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

    private JsonNode send(HttpRequest request) {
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
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw upstreamError(status, response.body());
        }
        try {
            var body = json.readTree(response.body());
            if (body == null || !body.isObject()) {
                throw malformed();
            }
            return body;
        } catch (JacksonException exception) {
            throw malformed();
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
