package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.*;
import static dev.graphharness.turn.TurnLoop.*;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Durable replay and provider-private assistant messages. Only normalized replies leave the gateway. */
@Component
public final class ProviderTurnJournal {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final KernelStore store;
    private final Set<UUID> active = new HashSet<>();

    public ProviderTurnJournal(KernelStore store) { this.store = store; }

    private record Entry(String digest, String reply, String failure) {}
    private record Error(String code, String dispatch, Telemetry telemetry) {}
    private record Continuation(Scope scope, Route route, Message message) {}

    public synchronized Reply begin(Request request) {
        String digest = digest(request);
        var previous = store.database().write(c -> {
            execute(c, """
                CREATE TABLE IF NOT EXISTS provider_turns (
                  id TEXT PRIMARY KEY, digest TEXT NOT NULL, reply TEXT, failure TEXT)
                """);
            execute(c, """
                CREATE TABLE IF NOT EXISTS provider_continuations (
                  ref TEXT PRIMARY KEY, binding TEXT NOT NULL, vendor TEXT NOT NULL)
                """);
            var entry = one(c, "SELECT digest, reply, failure FROM provider_turns WHERE id=?",
                r -> new Entry(r.getString(1),r.getString(2),r.getString(3)), request.requestId().toString());
            if (entry == null) execute(c, "INSERT INTO provider_turns(id,digest) VALUES(?,?)", request.requestId().toString(), digest);
            return entry;
        });
        if (previous == null) {
            active.add(request.requestId());
            return null;
        }
        if (!digest.equals(previous.digest())) throw failure("id_conflict","not_sent");
        if (previous.reply() != null) return JSON.readValue(previous.reply(), Reply.class);
        if (previous.failure() != null) {
            var error = JSON.readValue(previous.failure(), Error.class);
            throw new GatewayFailure(error.code(),error.dispatch(),error.telemetry());
        }
        throw active.contains(request.requestId()) ? failure("request_in_progress","unknown") : failure("outcome_unknown","unknown");
    }

    public synchronized void finish(Request request, Reply reply, String vendorMessage) {
        try {
            store.database().write(c -> {
                if (vendorMessage != null) {
                    var visible = reply.message();
                    execute(c, "INSERT INTO provider_continuations(ref,binding,vendor) VALUES(?,?,?)",
                        visible.continuationRef(), digest(new Continuation(request.scope(),request.route(),visible)), vendorMessage);
                }
                execute(c, "UPDATE provider_turns SET reply=? WHERE id=?", JSON.writeValueAsString(reply),request.requestId().toString());
                return null;
            });
        } finally { active.remove(request.requestId()); }
    }

    public synchronized void fail(Request request, GatewayFailure failure) {
        try {
            var error = new Error(failure.code, failure.dispatch, failure.telemetry);
            store.database().write(c -> {
                execute(c, "UPDATE provider_turns SET failure=? WHERE id=?", JSON.writeValueAsString(error),request.requestId().toString());
                return null;
            });
        } finally { active.remove(request.requestId()); }
    }

    public String restore(Request request, Message message) {
        var vendor = store.database().read(c -> one(c,
            "SELECT vendor FROM provider_continuations WHERE ref=? AND binding=?", r -> r.getString(1),
            message.continuationRef(),digest(new Continuation(request.scope(),request.route(),message))));
        if (vendor == null) throw failure("continuation_unavailable","not_sent");
        return vendor;
    }

    /** Keep request keys and accounting while dropping reply and continuation text for this conversation. */
    static void forgetConversation(Connection c, String projectId, String sessionId) throws SQLException {
        if (!KernelRouting.hasTable(c, "provider_turns")) return;
        execute(c, "CREATE TEMP TABLE forgotten_requests(id TEXT PRIMARY KEY)");
        if (KernelRouting.hasTable(c, "gateway_calls")) {
            execute(c, """
                INSERT OR IGNORE INTO forgotten_requests
                SELECT request_id FROM gateway_calls WHERE project_id=? AND json_extract(content,'$.invocation.sessionId')=?
                """, projectId, sessionId);
        }
        if (KernelRouting.hasTable(c, "session_turns")) {
            execute(c, """
                INSERT OR IGNORE INTO forgotten_requests
                SELECT json_extract(t.value,'$.requestId') FROM session_turns s, json_each(s.response,'$.trace') t
                WHERE s.project_id=? AND s.session_id=?
                """, projectId, sessionId);
        }
        if (KernelRouting.hasTable(c, "provider_continuations")) {
            execute(c, """
                DELETE FROM provider_continuations WHERE ref IN (
                    SELECT json_extract(reply,'$.message.continuationRef') FROM provider_turns
                    WHERE id IN (SELECT id FROM forgotten_requests))
                """);
        }
        execute(c, "UPDATE provider_turns SET reply=NULL WHERE id IN (SELECT id FROM forgotten_requests)");
    }

    private static GatewayFailure failure(String code,String dispatch) {
        return new GatewayFailure(code,dispatch,Telemetry.unknown());
    }

    private static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(JSON.writeValueAsString(value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
