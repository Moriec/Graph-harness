package dev.graphharness.kernel;

import static dev.graphharness.turn.TurnLoop.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProviderTurnJournalTest {
    @TempDir Path temp;
    final Request request = new Request(UUID.randomUUID(), new Scope("p","r","a","s",null),
        new Route("c","m",null), List.of(Message.user("hi")), List.of(), 10, Instant.now().plusSeconds(5));

    @Test void replaysAfterRestartAndNeverRedispatchesAnAmbiguousRequest() {
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var journal = new ProviderTurnJournal(store);
        assertNull(journal.begin(request));
        assertEquals("request_in_progress", assertThrows(GatewayFailure.class, () -> journal.begin(request)).code);
        assertEquals("outcome_unknown", assertThrows(GatewayFailure.class, () -> new ProviderTurnJournal(store).begin(request)).code);
        var changed = new Request(request.requestId(), request.scope(), request.route(), List.of(Message.user("changed")),
            List.of(), 10, request.deadline());
        assertEquals("id_conflict", assertThrows(GatewayFailure.class, () -> journal.begin(changed)).code);
        var reply = new Reply(request.requestId(), Message.assistant("OK",List.of(),null), Telemetry.unknown());
        journal.finish(request, reply, null);
        assertEquals(reply, new ProviderTurnJournal(store).begin(request));
    }
}
