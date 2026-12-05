package dev.graphharness.llm;

import static dev.graphharness.llm.LlmSettings.Kind.CHATGPT_PLUS;
import static dev.graphharness.llm.LlmSettings.Kind.OPENAI_API_KEY;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
final class OpenAiResponses {
    private static final URI API = URI.create("https://api.openai.com/v1/");
    private static final Duration INFERENCE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration CATALOG_TIMEOUT = Duration.ofSeconds(20);
    private static final List<String> NON_TEXT_MODEL_PREFIXES = List.of(
        "text-embedding-", "whisper-", "tts-", "gpt-4o-mini-tts", "gpt-4o-transcribe",
        "gpt-4o-mini-transcribe", "dall-e-", "gpt-image-", "omni-moderation-", "text-moderation-"
    );
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();
    private final URI base;

    OpenAiResponses() {
        this(API, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    OpenAiResponses(URI base, HttpClient http) {
        this.base = base;
        this.http = http;
    }

    record Model(String id, String label) { }

    record Response(String model, ArrayNode items, Long inputTokens, Long outputTokens) {
        String text() {
            var result = new StringBuilder();
            for (var item : items) {
                if ("message".equals(item.path("type").stringValue(""))) {
                    for (var content : item.path("content")) {
                        if ("output_text".equals(content.path("type").stringValue(""))) {
                            result.append(content.path("text").stringValue(""));
                        }
                    }
                }
            }
            return result.toString();
        }
    }

    List<Model> models(LlmSettings.Credential credential) {
        var builder = request("models", credential).timeout(CATALOG_TIMEOUT).GET();
        try {
            var catalog = json.readTree(send(builder.build(), credential));
            boolean plus = credential.kind() == CHATGPT_PLUS;
            var entries = catalog.path(plus ? "models" : "data");
            if (!entries.isArray()) {
                throw malformed();
            }
            var models = new ArrayList<Model>();
            for (var model : entries) {
                String id = model.path(plus ? "slug" : "id").stringValue("");
                if (id.isBlank() || (plus && !"list".equals(model.path("visibility").stringValue("")))) {
                    continue;
                }
                if (!plus && NON_TEXT_MODEL_PREFIXES.stream().anyMatch(id::startsWith)) {
                    continue;
                }
                models.add(new Model(id, model.path("display_name").stringValue(id)));
            }
            return List.copyOf(models);
        } catch (JacksonException exception) {
            throw malformed();
        }
    }

    Response respond(LlmSettings.Credential credential, String model, ArrayNode input,
                     ArrayNode tools, String choice) {
        var payload = json.createObjectNode().put("model", model).put("store", false).put("stream", true);
        payload.set("input", input);
        if (tools != null) {
            payload.set("tools", tools);
            payload.put("tool_choice", choice).put("parallel_tool_calls", false);
            payload.putArray("include").add("reasoning.encrypted_content");
        }
        if (credential.kind() == OPENAI_API_KEY) {
            payload.put("max_output_tokens", 2048);
        }
        var request = request("responses", credential).timeout(INFERENCE_TIMEOUT)
            .header("Content-Type", "application/json").header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
        return readStream(send(request, credential), credential, model);
    }

    private Response readStream(String stream, LlmSettings.Credential credential, String requested) {
        var items = json.createArrayNode();
        var data = new StringBuilder();
        try (var reader = new BufferedReader(new StringReader(stream))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.startsWith("data:")) {
                    String value = line.substring(5);
                    data.append(value.startsWith(" ") ? value.substring(1) : value).append('\n');
                } else if (line.isEmpty() && !data.isEmpty()) {
                    String event = data.toString().strip();
                    data.setLength(0);
                    if ("[DONE]".equals(event)) {
                        break;
                    }
                    var payload = json.readTree(event);
                    var response = payload.path("response");
                    switch (payload.path("type").stringValue("")) {
                        case "response.output_item.done" -> {
                            if (payload.path("item").isObject()) {
                                items.add(payload.path("item"));
                            }
                        }
                        case "response.completed" -> {
                            if (!response.isObject()) {
                                throw malformed();
                            }
                            if (items.isEmpty() && response.path("output") instanceof ArrayNode output) {
                                items = output;
                            }
                            var usage = response.path("usage");
                            return new Response(response.path("model").stringValue(requested), items,
                                tokenCount(usage.path("input_tokens")), tokenCount(usage.path("output_tokens")));
                        }
                        case "error", "response.failed" -> {
                            var error = response.path("error");
                            String code = error.path("code").stringValue(payload.path("code").stringValue(""));
                            throw upstreamError(502, code, credential);
                        }
                        case "response.incomplete" -> throw new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_rejected",
                            "Модель не завершила ответ. Попробуй сократить запрос или сменить модель.");
                        default -> { }
                    }
                }
            }
        } catch (IOException | JacksonException exception) {
            throw malformed();
        }
        throw malformed();
    }

    private static Long tokenCount(JsonNode node) {
        return node.isIntegralNumber() && node.longValue() >= 0 ? node.longValue() : null;
    }

    private HttpRequest.Builder request(String path, LlmSettings.Credential credential) {
        return HttpRequest.newBuilder(base.resolve(path)).header("Authorization", "Bearer " + credential.token());
    }

    private String send(HttpRequest request, LlmSettings.Credential credential) {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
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
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String code = "";
            try {
                code = json.readTree(response.body()).path("error").path("code").stringValue("");
            } catch (JacksonException ignored) {
                // Some gateway errors contain no JSON body. The HTTP status still identifies the failure.
            }
            throw upstreamError(response.statusCode(), code, credential);
        }
        return response.body();
    }

    private static LlmProblem upstreamError(int status, String code, LlmSettings.Credential credential) {
        if ("subscription_sharing_usage_limit_exceeded".equals(code)
                || (status == 429 && credential.kind() == CHATGPT_PLUS)) {
            return new LlmProblem(HttpStatus.TOO_MANY_REQUESTS, "chatgpt_usage_limit",
                "Достигнут лимит ChatGPT Plus. Проверь раздел «Использование» в ChatGPT.");
        }
        if (status == 429 || "rate_limit_exceeded".equals(code) || "insufficient_quota".equals(code)) {
            return new LlmProblem(HttpStatus.TOO_MANY_REQUESTS, "openai_rate_limit",
                "OpenAI ограничил запросы. Проверь лимиты и баланс проекта API.");
        }
        if (status == 401 || "subscription_sharing_invalid_user".equals(code)) {
            return credential.kind() == CHATGPT_PLUS
                ? new LlmProblem(HttpStatus.CONFLICT, "chatgpt_sign_in_required", "Войди в ChatGPT заново.")
                : new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_auth_failed", "OpenAI отклонил API-ключ.");
        }
        if ("model_not_found".equals(code) || status == 404) {
            return new LlmProblem(HttpStatus.BAD_GATEWAY, "model_unavailable", "Модель недоступна для этого подключения.");
        }
        if ("subscription_sharing_user_not_eligible".equals(code) || "subscription_sharing_unsupported_capability".equals(code)) {
            return new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_rejected",
                "ChatGPT отклонил запрос для этой модели или подключения.");
        }
        if (status >= 500) {
            return unavailable();
        }
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_rejected",
            "OpenAI отклонил запрос. Проверь подключение и модель.");
    }

    private static LlmProblem malformed() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_invalid_response", "OpenAI вернул неполный ответ.");
    }

    private static LlmProblem unavailable() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_unavailable", "OpenAI временно недоступен.");
    }
}
