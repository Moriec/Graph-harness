package dev.graphharness.llm;

import static dev.graphharness.turn.TurnLoop.*;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/llm/turns")
final class ProviderTurnController {
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private final ProviderTurnGateway gateway;
    ProviderTurnController(ProviderTurnGateway gateway) { this.gateway=gateway; }
    record Error(UUID requestId,String code,String message,String dispatch,Telemetry telemetry) {}

    @PostMapping ResponseEntity<?> complete(@RequestBody JsonNode body,
            @RequestAttribute(value="graphHarnessProviderTurn",required=false) Boolean trusted) {
        if (!Boolean.TRUE.equals(trusted)) return ResponseEntity.status(401).build();
        Request request;
        try { request=JSON.treeToValue(body,Request.class); }
        catch (JacksonException | IllegalArgumentException bad) { return invalid(); }
        try { return ResponseEntity.ok(gateway.complete(request)); }
        catch (GatewayFailure failure) {
            var error=new Error(request==null ? null : request.requestId(),failure.code,
                "Gateway turn failed: "+failure.code,failure.dispatch,failure.telemetry);
            int status=switch (failure.code) {
                case "invalid_request" -> 400;
                case "auth_required" -> 403;
                case "budget_exhausted","rate_limited","gateway_busy" -> 429;
                case "deadline_exceeded" -> 504;
                case "invalid_response" -> 502;
                case "upstream_unavailable" -> 503;
                case "output_limit","unsupported_route","context_too_large","model_refusal" -> 422;
                default -> 409;
            };
            return ResponseEntity.status(status).body(error);
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Error> invalid() {
        return ResponseEntity.badRequest().body(new Error(null,"invalid_request","Malformed turn request.","not_sent",Telemetry.unknown()));
    }
}
