package dev.graphharness.turn;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Kernel side of the v1 single-turn gateway contract. A loop owns exactly one session. */
public final class TurnLoop {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Scope(String projectId, String runId, String agentId, String sessionId, String taskId) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Route(String connectionId, String model, String effort) {
        public Route {
            if (effort != null && effort.isBlank()) effort = null;
        }
    }
    public record Tool(String name, String description, Map<String,Object> inputSchema) {}
    public record Call(String callId, String name, Map<String,Object> arguments) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(String role, String text, List<Call> toolCalls, String continuationRef,
                          String callId, String status, String content) {
        public static Message user(String text) {
            return new Message("user", text, null, null, null, null, null);
        }
        public static Message assistant(String text, List<Call> calls, String ref) {
            return new Message("assistant", text, List.copyOf(calls), ref, null, null, null);
        }
        static Message tool(Call call, String status, String content) {
            return new Message("tool", null, null, null, call.callId(), status, content);
        }
    }

    public record Request(UUID requestId, Scope scope, Route route, List<Message> messages,
                          List<Tool> tools, int maxOutputTokens, Instant deadline) {}
    public record Usage(Long inputTokens, Long cachedInputTokens, Long outputTokens) {
        public Usage {
            if (negative(inputTokens) || negative(cachedInputTokens) || negative(outputTokens)) {
                throw new IllegalArgumentException("Invalid usage");
            }
        }
        private static boolean negative(Long value) { return value != null && value < 0; }
    }

    public record Quota(String scope, String window, String unit, java.math.BigDecimal remaining,
                        Instant observedAt, Instant resetsAt) {
        public Quota {
            if (scope == null || scope.isBlank() || window == null || window.isBlank()
                    || unit == null || !List.of("requests","tokens","percent","credits").contains(unit)
                    || remaining == null || remaining.signum() < 0 || observedAt == null) {
                throw new IllegalArgumentException("Invalid quota");
            }
        }
    }

    public record Telemetry(String model, String providerRequestId, Usage usage, List<Quota> quotas) {
        public Telemetry {
            Objects.requireNonNull(usage);
            quotas = List.copyOf(quotas);
        }
        public static Telemetry unknown() { return new Telemetry(null,null,new Usage(null,null,null), List.of()); }
    }

    public record Reply(UUID requestId, Message message, Telemetry telemetry) {}
    public record Trace(UUID requestId, String state, Telemetry telemetry, String dispatch,
                        Instant startedAt, long latencyMs) {}
    public record ToolTrace(UUID requestId, String name, String state, Instant startedAt, long latencyMs) {}
    public record Result(String state, List<Message> messages) {}

    public interface Gateway { Reply complete(Request request); }

    /** The tool implementation validates its own arguments and current grant before acting. */
    public interface Tools {
        List<Tool> allowed(Scope scope);
        String executeAuthorized(Scope scope, Call call);
    }

    public static class ToolFailure extends RuntimeException {
        public ToolFailure(String code) { super(code); }
    }

    public static final class GatewayFailure extends RuntimeException {
        public final String code;
        public final String dispatch;
        public final Telemetry telemetry;

        public GatewayFailure(String code, String dispatch, Telemetry telemetry) {
            super(code);
            this.code = code;
            this.dispatch = dispatch;
            this.telemetry = telemetry;
        }
    }

    private final Gateway gateway;
    public TurnLoop(Gateway gateway) { this.gateway = Objects.requireNonNull(gateway); }

    public Result run(Scope scope, Route route, List<Message> history, Tools tools,
                      Consumer<Trace> audit, BooleanSupplier cancelled, Instant deadline,
                      int maxTurns, int maxOutputTokens) {
        return run(scope, route, history, tools, audit, ignored -> {}, cancelled, deadline, maxTurns, maxOutputTokens);
    }

    public Result run(Scope scope, Route route, List<Message> history, Tools tools,
                      Consumer<Trace> audit, Consumer<ToolTrace> toolAudit, BooleanSupplier cancelled, Instant deadline,
                      int maxTurns, int maxOutputTokens) {
        if (maxTurns < 1 || maxOutputTokens < 1) throw new IllegalArgumentException("Invalid turn budget");
        var messages = new ArrayList<>(history);
        var used = new HashSet<String>();
        for (Message message : history) {
            if (message.toolCalls() != null) message.toolCalls().forEach(call -> used.add(call.callId()));
        }
        for (int step = 0; step < maxTurns; step++) {
            var stop = stopped(cancelled, deadline);
            if (stop != null) return new Result(stop, List.copyOf(messages));
            var request = new Request(UUID.randomUUID(), scope, route, List.copyOf(messages),
                    List.copyOf(tools.allowed(scope)), maxOutputTokens, deadline);
            Reply reply;
            var callStarted = Instant.now();
            long callNanos = System.nanoTime();
            try {
                reply = gateway.complete(request);
            } catch (GatewayFailure failure) {
                String state = "unknown".equals(failure.dispatch) ? "outcome_unknown" : failure.code;
                audit.accept(new Trace(request.requestId(), state, failure.telemetry, failure.dispatch, callStarted, elapsed(callNanos)));
                return new Result(state, List.copyOf(messages));
            }
            boolean matched = reply != null && request.requestId().equals(reply.requestId());
            if (!matched || reply.telemetry() == null || !valid(reply.message(), used)) {
                var known = matched && reply.telemetry() != null ? reply.telemetry() : Telemetry.unknown();
                audit.accept(new Trace(request.requestId(), "invalid_response", known,
                    matched ? "sent" : "unknown", callStarted, elapsed(callNanos)));
                return new Result("invalid_response", List.copyOf(messages));
            }
            audit.accept(new Trace(request.requestId(), "reply", reply.telemetry(), "sent", callStarted, elapsed(callNanos)));
            stop = stopped(cancelled, deadline);
            if (stop != null) return new Result(stop, List.copyOf(messages));
            messages.add(reply.message());
            if (reply.message().toolCalls().isEmpty()) return new Result("completed", List.copyOf(messages));
            List<Call> calls = reply.message().toolCalls();
            for (int i = 0; i < calls.size(); i++) {
                Call call = calls.get(i);
                stop = stopped(cancelled, deadline);
                if (stop != null) return finishBatch(stop, messages, calls, i);
                var toolStarted = Instant.now();
                long toolNanos = System.nanoTime();
                if (!permits(request.tools(), call) || !permits(tools.allowed(scope), call)) {
                    toolAudit.accept(new ToolTrace(request.requestId(), null, "permission_denied", toolStarted,
                        elapsed(toolNanos)));
                    messages.add(Message.tool(call, "error", "Permission denied"));
                    return finishBatch("permission_denied", messages, calls, i + 1);
                }
                try {
                    String result = Objects.requireNonNull(tools.executeAuthorized(scope, call));
                    messages.add(Message.tool(call, "ok", result));
                } catch (SecurityException denied) {
                    toolAudit.accept(new ToolTrace(request.requestId(), call.name(), "permission_denied", toolStarted,
                        elapsed(toolNanos)));
                    messages.add(Message.tool(call, "error", "Permission denied"));
                    return finishBatch("permission_denied", messages, calls, i + 1);
                } catch (ToolFailure failure) {
                    toolAudit.accept(new ToolTrace(request.requestId(), call.name(), failure.getMessage(), toolStarted,
                        elapsed(toolNanos)));
                    messages.add(Message.tool(call, "error", failure.getMessage()));
                    return finishBatch(failure.getMessage(), messages, calls, i + 1);
                } catch (RuntimeException failure) {
                    toolAudit.accept(new ToolTrace(request.requestId(), call.name(), "tool_error", toolStarted,
                        elapsed(toolNanos)));
                    messages.add(Message.tool(call, "error", "Tool failed"));
                    return finishBatch("tool_error", messages, calls, i + 1);
                }
                toolAudit.accept(new ToolTrace(request.requestId(), call.name(), "ok", toolStarted, elapsed(toolNanos)));
            }
        }
        return new Result("turn_limit", List.copyOf(messages));
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static Result finishBatch(String state, List<Message> messages, List<Call> calls, int firstSkipped) {
        for (int i = firstSkipped; i < calls.size(); i++) {
            messages.add(Message.tool(calls.get(i), "error", "Skipped: " + state));
        }
        return new Result(state, List.copyOf(messages));
    }

    private static String stopped(BooleanSupplier cancelled, Instant deadline) {
        if (cancelled.getAsBoolean()) return "cancelled";
        return Instant.now().isBefore(deadline) ? null : "deadline_exceeded";
    }

    private static boolean permits(List<Tool> allowed, Call call) {
        return allowed.stream().anyMatch(tool -> tool.name().equals(call.name()));
    }

    private static boolean valid(Message message, HashSet<String> used) {
        if (message == null || !"assistant".equals(message.role()) || message.toolCalls() == null
                || message.text() == null || (message.text().isEmpty() && message.toolCalls().isEmpty())
                || message.status() != null || message.callId() != null || message.content() != null) return false;
        for (Call call : message.toolCalls()) {
            if (call == null || call.callId() == null || call.callId().isBlank() || !used.add(call.callId())
                    || call.name() == null || !call.name().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                    || call.arguments() == null) return false;
        }
        return true;
    }
}
