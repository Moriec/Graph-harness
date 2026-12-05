package dev.graphharness.llm;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

@Service
final class LlmGateway {
    private static final Logger LOG = LoggerFactory.getLogger(LlmGateway.class);
    private static final int MAX_PROMPT_LENGTH = 20_000;
    private static final String TEST_NAMESPACE = "local_probe";
    private static final String TEST_FUNCTION = "make_code";
    private final LlmSettings settings;
    private final OpenAiResponses openAi;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Semaphore inferenceSlots = new Semaphore(2);

    LlmGateway(LlmSettings settings, OpenAiResponses openAi) {
        this.settings = settings;
        this.openAi = openAi;
    }

    record Reply(String model, String text, Long inputTokens, Long outputTokens) { }

    private record Route(LlmSettings.Role role, LlmSettings.Credential credential) { }

    List<OpenAiResponses.Model> models(String connectionId) {
        return openAi.models(settings.credential(connectionId));
    }

    Reply respond(UUID roleId, String rawPrompt) {
        String prompt = LlmSettings.text(rawPrompt, MAX_PROMPT_LENGTH,
            "Введи сообщение длиной до 20 000 символов.");
        return withRoute(roleId, route -> {
            var response = openAi.respond(route.credential(), route.role().model(), input(prompt), null, null);
            if (response.text().isBlank()) {
                throw new LlmProblem(HttpStatus.BAD_GATEWAY, "openai_invalid_response", "Модель вернула пустой ответ.");
            }
            return new Reply(response.model(), response.text(), response.inputTokens(), response.outputTokens());
        });
    }

    Reply testTool(UUID roleId) {
        return withRoute(roleId, this::completeToolCheck);
    }

    private Reply completeToolCheck(Route route) {
        var input = input("Call local_probe.make_code. When you receive the result, reply with its code value exactly, with no other text.");
        var tools = (ArrayNode) json.readTree("""
            [{
              "type":"namespace","name":"local_probe","description":"Graph Harness diagnostic functions.",
              "tools":[{"type":"function","name":"make_code","description":"Generates a one-time diagnostic code.",
                "parameters":{"type":"object","properties":{},"additionalProperties":false},"strict":true}]
            }]
            """);
        var first = openAi.respond(route.credential(), route.role().model(), input, tools, "required");
        var calls = first.items().valueStream().filter(item -> "function_call".equals(item.path("type").stringValue("")))
            .toList();
        if (calls.size() != 1) {
            throw toolFailed();
        }
        String callId = validateCall(calls.getFirst());

        String code = UUID.randomUUID().toString();
        input.addAll(first.items());
        input.addObject().put("type", "function_call_output").put("call_id", callId)
            .put("output", json.createObjectNode().put("code", code).toString());
        var second = openAi.respond(route.credential(), route.role().model(), input, tools, "none");
        if (!code.equals(second.text().strip())) {
            throw toolFailed();
        }
        return new Reply(second.model(), second.text(), sum(first.inputTokens(), second.inputTokens()),
            sum(first.outputTokens(), second.outputTokens()));
    }

    private String validateCall(JsonNode call) {
        String callId = call.path("call_id").stringValue("");
        if (callId.isBlank() || !TEST_NAMESPACE.equals(call.path("namespace").stringValue(""))
                || !TEST_FUNCTION.equals(call.path("name").stringValue(""))) {
            throw toolFailed();
        }
        try {
            var args = json.readTree(call.path("arguments").stringValue(""));
            if (args == null || !args.isObject() || !args.isEmpty()) {
                throw toolFailed();
            }
        } catch (JacksonException exception) {
            throw toolFailed();
        }
        return callId;
    }

    private Reply withRoute(UUID roleId, Function<Route, Reply> call) {
        if (!inferenceSlots.tryAcquire()) {
            throw new LlmProblem(HttpStatus.TOO_MANY_REQUESTS, "inference_busy",
                "Harness уже выполняет два запроса. Дождись завершения одного из них.");
        }
        var start = System.nanoTime();
        try {
            var role = settings.role(roleId);
            var credential = settings.credential(role.connectionId());
            var reply = call.apply(new Route(role, credential));
            LOG.info("LLM request completed role={} connectionType={} model={} inputTokens={} outputTokens={} durationMs={}",
                roleId, credential.kind(), role.model(), reply.inputTokens(), reply.outputTokens(), elapsedMillis(start));
            return reply;
        } catch (LlmProblem problem) {
            LOG.info("LLM request failed role={} code={} durationMs={}", roleId, problem.code(), elapsedMillis(start));
            throw problem;
        } finally {
            inferenceSlots.release();
        }
    }

    private ArrayNode input(String prompt) {
        var input = json.createArrayNode();
        input.addObject().put("role", "user").put("content", prompt);
        return input;
    }

    private static long elapsedMillis(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static Long sum(Long first, Long second) {
        return first == null || second == null ? null : first + second;
    }

    private static LlmProblem toolFailed() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "tool_check_failed", "Модель не завершила проверку вызова функции.");
    }
}
