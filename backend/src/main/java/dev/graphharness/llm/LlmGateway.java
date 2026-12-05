package dev.graphharness.llm;

import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

@Service
final class LlmGateway {
    private static final Logger LOG = LoggerFactory.getLogger(LlmGateway.class);
    private static final int MAX_PROMPT_LENGTH = 20_000;
    private static final String TEST_FUNCTION = "make_code";
    private final LlmSettings settings;
    private final ManagedLiteLlm proxy;
    private final LiteLlmClient client;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Semaphore inferenceSlots = new Semaphore(2);

    LlmGateway(LlmSettings settings, ManagedLiteLlm proxy, LiteLlmClient client) {
        this.settings = settings;
        this.proxy = proxy;
        this.client = client;
    }

    record Reply(String model, String text, Long inputTokens, Long outputTokens) { }

    Reply respond(UUID roleId, String rawPrompt) {
        String prompt = LlmSettings.text(rawPrompt, MAX_PROMPT_LENGTH, "Введи сообщение длиной до 20 000 символов.");
        return withRoute(roleId, route -> {
            var response = client.complete(route.endpoint(), route.target().alias(), input(prompt), null, null, null, diagnostic(route.target()));
            if (response.text().isBlank()) {
                throw LiteLlmClient.malformed();
            }
            return new Reply(route.target().role().model(), response.text(), response.inputTokens(), response.outputTokens());
        });
    }

    Reply testTool(UUID roleId) {
        return withRoute(roleId, this::completeToolCheck);
    }

    private Reply completeToolCheck(ManagedLiteLlm.Route<LlmSettings.Target> route) {
        var messages = input("Call " + TEST_FUNCTION
            + ". When you receive the result, reply with its code value exactly, with no other text.");
        var tools = json.createArrayNode();
        var function = tools.addObject().put("type", "function").putObject("function")
            .put("name", TEST_FUNCTION).put("description", "Generates a one-time diagnostic code.");
        var parameters = function.putObject("parameters").put("type", "object").put("additionalProperties", false);
        parameters.putObject("properties");

        var endpoint = route.endpoint();
        String alias = route.target().alias();
        // Z.AI accepts only automatic tool selection.
        boolean automaticToolChoice = route.target().kind() == LlmSettings.Kind.ZAI_API_KEY;
        var first = client.complete(endpoint, alias, messages, tools, automaticToolChoice ? "auto" : "required", null, diagnostic(route.target()));
        String callId = validateCall(first.message());

        String code = UUID.randomUUID().toString();
        // Preserve provider data attached to the tool call, such as Gemini thought signatures.
        messages.add(first.message());
        messages.addObject().put("role", "tool").put("tool_call_id", callId)
            .put("content", json.createObjectNode().put("code", code).toString());
        var second = client.complete(endpoint, alias, messages, tools, automaticToolChoice ? null : "none", null, diagnostic(route.target()));
        if (!code.equals(second.text().strip()) || !second.message().path("tool_calls").isEmpty()) {
            throw toolFailed();
        }
        return new Reply(route.target().role().model(), second.text(), sum(first.inputTokens(), second.inputTokens()),
            sum(first.outputTokens(), second.outputTokens()));
    }

    private static LiteLlmClient.Invocation diagnostic(LlmSettings.Target target) {
        return new LiteLlmClient.Invocation(UUID.randomUUID().toString(), null, null, null, null,
            target.role().connectionId(), target.role().model());
    }

    private String validateCall(JsonNode message) {
        var calls = message.path("tool_calls");
        if (!calls.isArray() || calls.size() != 1) {
            throw toolFailed();
        }
        var call = calls.path(0);
        var function = call.path("function");
        String callId = call.path("id").stringValue("");
        if (callId.isBlank() || !"function".equals(call.path("type").stringValue(""))
                || !TEST_FUNCTION.equals(function.path("name").stringValue(""))) {
            throw toolFailed();
        }
        try {
            var args = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(function.path("arguments").stringValue(""));
            if (args == null || !args.isObject() || !args.isEmpty()) {
                throw toolFailed();
            }
        } catch (JacksonException exception) {
            throw toolFailed();
        }
        return callId;
    }

    private Reply withRoute(UUID roleId, Function<ManagedLiteLlm.Route<LlmSettings.Target>, Reply> call) {
        if (!inferenceSlots.tryAcquire()) {
            throw new LlmProblem(HttpStatus.TOO_MANY_REQUESTS, "inference_busy",
                "Harness уже выполняет два запроса. Дождись завершения одного из них.");
        }
        var start = System.nanoTime();
        try {
            return proxy.withProxy(() -> settings.route(roleId), route -> {
                var reply = call.apply(route);
                LOG.info("LLM request completed role={} connectionType={} model={} inputTokens={} outputTokens={} durationMs={}",
                    roleId, route.target().kind(), reply.model(), reply.inputTokens(), reply.outputTokens(), elapsedMillis(start));
                return reply;
            });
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
