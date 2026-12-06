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

    @Test void deletingChatRemovesLinkedProviderTextWithoutEnablingRedispatch() {
        var store = new KernelStore(temp.resolve("journal.sqlite"));
        var project = store.openPersonal();
        String id = project.personalSessionId();
        var provider = new ProviderTurnJournal(store);
        var req = new Request(UUID.randomUUID(), new Scope(project.id(), "run", "agent", id, null), request.route(),
            request.messages(), List.of(), 10, request.deadline());
        assertNull(provider.begin(req));
        var assistant = Message.assistant("private response", List.of(), "private-reference");
        var reply = new Reply(req.requestId(), assistant, Telemetry.unknown());
        provider.finish(req, reply, "private provider message");
        assertEquals("private provider message", provider.restore(req, assistant));
        var turns = new TurnJournal(store);
        var reservation = turns.begin(project.id(), id, new SessionTurns.Input("turn", "question"));
        var trace = new Trace(req.requestId(), "completed", Telemetry.unknown(), "sent", Instant.now(), 1);
        turns.finish(project.id(), id, "turn", reservation.leaseId(),
            new SessionTurns.Outcome("completed", "private response", List.of(trace)), List.of(assistant), false, null, 1);
        // Unrelated provider request has a distinct replay key.
        assertNull(provider.begin(request));
        var independent = new Reply(request.requestId(), Message.assistant("other response", List.of(), null), Telemetry.unknown());
        provider.finish(request, independent, null);

        new MemoryStore(store, null).deleteConversation(project.id(), id, new PersonalConversations.Delete("del", List.of()));
        assertEquals("outcome_unknown", assertThrows(GatewayFailure.class, () -> provider.begin(req)).code);
        assertEquals("continuation_unavailable", assertThrows(GatewayFailure.class, () -> provider.restore(req, assistant)).code);
        assertEquals(independent, provider.begin(request));
    }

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
