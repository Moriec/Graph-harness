package dev.graphharness.llm;

import static dev.graphharness.turn.TurnLoop.*;

import dev.graphharness.kernel.ProviderTurnJournal;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Service;

@Service
public final class ProviderTurnGateway implements Gateway {
    private final LlmSettings settings;
    private final ManagedLiteLlm proxy;
    private final LiteLlmClient client;
    private final ProviderTurnJournal journal;
    private final Semaphore slots = new Semaphore(2);

    ProviderTurnGateway(LlmSettings settings, ManagedLiteLlm proxy, LiteLlmClient client, ProviderTurnJournal journal) {
        this.settings=settings;
        this.proxy=proxy;
        this.client=client;
        this.journal=journal;
    }

    @Override public Reply complete(Request request) {
        ProviderMessages.validate(request);
        var previous = journal.begin(request);
        if (previous != null) return previous;
        try {
            var input = ProviderMessages.convert(request,journal);
            if (!Instant.now().isBefore(request.deadline())) throw failure("deadline_exceeded","not_sent");
            if (Thread.currentThread().isInterrupted()) throw failure("cancelled","not_sent");
            if (!slots.tryAcquire()) throw failure("gateway_busy","not_sent");
            try {
                return proxy.withProxy(() -> settings.turnRoute(request.route().connectionId(),request.route().model()),
                    route -> dispatch(request,input,route),request.deadline());
            } finally { slots.release(); }
        } catch (LlmProblem problem) {
            var failure = normalize(problem);
            journal.fail(request, failure);
            throw failure;
        } catch (GatewayFailure failure) {
            journal.fail(request,failure);
            throw failure;
        } catch (RuntimeException unexpected) {
            var failure = failure("outcome_unknown","unknown");
            journal.fail(request,failure);
            throw failure;
        }
    }

    private Reply dispatch(Request r, ProviderMessages.Input input, ManagedLiteLlm.Route<LlmSettings.Target> route) {
        var scope=r.scope();
        var effort=r.route().effort();
        if (effort!=null && !Set.of("minimal","low","medium","high","xhigh").contains(effort))
            throw failure("unsupported_route","not_sent");
        var limits=new LiteLlmClient.Limits(r.maxOutputTokens(),effort,r.deadline());
        var invocation=new LiteLlmClient.Invocation(r.requestId().toString(),scope.projectId(),scope.runId(),
            scope.agentId(),scope.sessionId(),r.route().connectionId(),r.route().model());
        if (Thread.currentThread().isInterrupted()) throw failure("cancelled","not_sent");
        var nativeReply=client.complete(route.endpoint(),route.target().alias(),input.history(),input.tools(),null,limits,invocation);
        var telemetry=new Telemetry(nativeReply.reportedModel(),nativeReply.providerRequestId(),
            new Usage(nativeReply.inputTokens(),nativeReply.cachedInputTokens(),nativeReply.outputTokens()),nativeReply.quotas());
        if (Thread.currentThread().isInterrupted()) throw new GatewayFailure("cancelled","sent",telemetry);
        if (!Instant.now().isBefore(r.deadline())) throw new GatewayFailure("deadline_exceeded","sent",telemetry);
        var message=ProviderMessages.assistant(r,nativeReply.message(),telemetry);
        var reply=new Reply(r.requestId(),message,telemetry);
        journal.finish(r,reply,message.continuationRef()==null ? null : nativeReply.message().toString());
        return reply;
    }

    private static GatewayFailure normalize(LlmProblem e) {
        var usage=e.accounting();
        var telemetry=usage==null ? Telemetry.unknown() : new Telemetry(usage.reportedModel(),usage.providerRequestId(),
            new Usage(usage.inputTokens(),usage.cachedInputTokens(),usage.outputTokens()),usage.quotas());
        String code = switch (usage==null ? e.code() : usage.state()) {
            case "deadline_before_dispatch", "deadline_exceeded" -> "deadline_exceeded";
            case "chatgpt_sign_in_required", "provider_auth_failed" -> "auth_required";
            case "model_unavailable", "connection_not_found", "unsupported_route" -> "unsupported_route";
            case "provider_rate_limit" -> "rate_limited";
            case "provider_invalid_response", "invalid_response" -> "invalid_response";
            case "provider_rejected" -> "unsupported_route";
            case "output_limit", "model_refusal", "cancelled", "budget_exhausted", "budget_unverifiable",
                 "budget_policy_missing", "request_in_progress", "outcome_unknown", "id_conflict" -> usage==null ? e.code() : usage.state();
            default -> "upstream_unavailable";
        };
        if (Thread.currentThread().isInterrupted()) code="cancelled";
        return new GatewayFailure(code, usage==null ? "not_sent" : usage.dispatch(),telemetry);
    }

    private static GatewayFailure failure(String code,String dispatch) {
        return new GatewayFailure(code,dispatch,Telemetry.unknown());
    }
}
