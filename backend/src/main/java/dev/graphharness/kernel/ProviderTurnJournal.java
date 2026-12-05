package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.*;
import static dev.graphharness.turn.TurnLoop.*;

import java.nio.charset.StandardCharsets;
import java.security.*;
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
