package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Deterministic operator-enabled demo route. Never contacts a provider. */
final class DemoTurnGateway implements Gateway {
    @Override public Reply complete(Request request) {
        if (!"fixture".equals(request.route().connectionId()) || !"demo".equals(request.route().model())) {
            throw new GatewayFailure("unsupported_route","not_sent",Telemetry.unknown());
        }
        var last = request.messages().getLast();
        Message message;
        if ("tool".equals(last.role())) {
            message = Message.assistant("Результат инструмента: " + last.content(), List.of(), null);
        } else {
            var calls = request.tools().stream().filter(t -> List.of("list_peers","read_goal").contains(t.name()))
                    .map(t -> new Call(UUID.randomUUID().toString(),t.name(), Map.of())).toList();
            message = Message.assistant(calls.isEmpty() ? "Инструменты не выбраны." : "", calls,null);
        }
        return new Reply(request.requestId(),message,new Telemetry("demo",null,new Usage(null,null,null), List.of()));
    }
}
