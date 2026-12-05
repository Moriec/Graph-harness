package dev.graphharness.llm;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
final class LlmSettings {
    static final String PLUS_ID = "chatgpt-plus";
    private static final Logger LOG = LoggerFactory.getLogger(LlmSettings.class);
    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(3);
    private static final String CONSENT_REQUIRED =
        "Разреши Graph Harness использовать тариф ChatGPT, чтобы запросы могли расходовать лимит Plus.";

    enum Kind { CHATGPT_PLUS, OPENAI_API_KEY }

    record Connection(String id, String label, Kind kind, boolean connected) { }
    record Role(UUID id, String name, String connectionId, String model) { }
    record OAuthState(String status, String message) { }
    record Snapshot(List<Connection> connections, List<Role> roles, OAuthState oauth,
                    boolean storagePersistent, String storageMessage) { }
    record Credential(Kind kind, String token) {
        @Override
        public String toString() {
            return kind.name();
        }
    }

    private final LlmStore store;
    private final ChatGptOAuth oauth;
    private ChatGptOAuth.Attempt attempt;
    private String signInError;
    private ChatGptOAuth.Session pendingRefresh;

    LlmSettings(LlmStore store, ChatGptOAuth oauth) {
        this.store = store;
        this.oauth = oauth;
    }

    synchronized Snapshot snapshot() {
        var state = store.snapshot();
        var connections = new ArrayList<Connection>();
        connections.add(new Connection(PLUS_ID, "ChatGPT Plus", Kind.CHATGPT_PLUS, hasAccess(state.chatGpt())));
        state.keys().forEach(key -> connections.add(view(key)));
        String message = signInError;
        if (message == null && state.chatGpt() != null && state.chatGpt().consentRequired()) {
            message = CONSENT_REQUIRED;
        }
        String status = attempt != null ? "PENDING" : message == null ? "IDLE" : "ERROR";
        return new Snapshot(List.copyOf(connections), state.roles(), new OAuthState(status, message),
            store.persistent(), store.storageMessage());
    }

    Connection addApiKey(String label, String rawKey) {
        String name = text(label, 80, "Укажи название подключения.");
        String key = rawKey == null ? "" : rawKey.strip();
        if (!key.matches("[!-~]{8,512}")) {
            throw LlmProblem.invalid("Введи корректный API-ключ OpenAI.");
        }
        var entry = new LlmStore.ApiKey(UUID.randomUUID().toString(), name, key);
        store.update(state -> {
            var keys = new ArrayList<>(state.keys());
            keys.add(entry);
            return new LlmStore.State(state.hostId(), state.chatGpt(), keys, state.roles());
        });
        return view(entry);
    }

    void removeConnection(String id) {
        if (PLUS_ID.equals(id)) {
            endChatGptSession(false);
            return;
        }
        store.update(state -> {
            var keys = state.keys().stream().filter(key -> !key.id().equals(id)).toList();
            if (keys.size() == state.keys().size()) {
                throw connectionNotFound();
            }
            return new LlmStore.State(state.hostId(), state.chatGpt(), keys, detachRoles(state.roles(), id));
        });
    }

    void forgetChatGpt() {
        endChatGptSession(true);
    }

    private synchronized void endChatGptSession(boolean forget) {
        var previous = pendingRefresh == null ? store.snapshot().chatGpt() : pendingRefresh;
        cancelSignIn();
        var registration = forget || previous == null ? null : registrationOnly(previous);
        store.update(state -> new LlmStore.State(state.hostId(), registration, state.keys(),
            forget ? detachRoles(state.roles(), PLUS_ID) : state.roles()));
        pendingRefresh = null;
        if (hasAccess(previous) && !revokeQuietly(previous)) {
            signInError = "Локальная сессия завершена. Проверь отзыв доступа в настройках ChatGPT.";
        }
    }

    private static List<Role> detachRoles(List<Role> roles, String id) {
        return roles.stream().map(role -> id.equals(role.connectionId())
            ? new Role(role.id(), role.name(), null, null) : role).toList();
    }

    synchronized URI startSignIn() {
        if (attempt != null) {
            throw new LlmProblem(HttpStatus.CONFLICT, "sign_in_pending", "Вход через ChatGPT уже открыт.");
        }
        var state = store.snapshot();
        var session = state.chatGpt();
        signInError = null;
        try {
            var next = oauth.begin(state.hostId(), session == null ? null : session.clientId(),
                session == null ? null : session.subject(), null, session != null && session.consentRequired());
            attempt = next;
            next.result().whenComplete((signedIn, error) -> finishSignIn(next, signedIn, error));
            return next.authorizationUrl();
        } catch (Exception exception) {
            throw new LlmProblem(HttpStatus.BAD_GATEWAY, "oauth_failed", "Не удалось открыть вход через ChatGPT.");
        }
    }

    @PreDestroy
    synchronized void cancelSignIn() {
        var previous = attempt;
        attempt = null;
        signInError = null;
        if (previous != null) {
            previous.close();
        }
    }

    private synchronized void finishSignIn(ChatGptOAuth.Attempt completed, ChatGptOAuth.Session session, Throwable error) {
        if (attempt != completed) {
            if (session != null) {
                revokeQuietly(session);
            }
            return;
        }
        attempt = null;
        if (error != null) {
            signInError = "Вход через ChatGPT не завершился. Проверь аккаунт и разрешение на использование тарифа.";
            return;
        }
        try {
            store.update(state -> new LlmStore.State(state.hostId(), session, state.keys(), state.roles()));
            pendingRefresh = null;
        } catch (LlmProblem problem) {
            revokeQuietly(session);
            signInError = problem.getMessage();
        }
    }

    private boolean revokeQuietly(ChatGptOAuth.Session session) {
        try {
            oauth.revoke(session);
            return true;
        } catch (Exception exception) {
            LOG.warn("Could not confirm ChatGPT OAuth session revocation");
            return false;
        }
    }

    Role saveRole(UUID id, String rawName, String connectionId, String rawModel) {
        String name = text(rawName, 80, "Укажи имя агента.");
        boolean configured = connectionId != null && !connectionId.isBlank();
        String model = configured ? text(rawModel, 160, "Выбери модель для подключения.") : null;
        if (model != null && !model.matches("[A-Za-z0-9._:/-]+")) {
            throw LlmProblem.invalid("Некорректный идентификатор модели.");
        }
        var updated = new Role(id, name, configured ? connectionId : null, model);
        store.update(state -> {
            if (configured && !PLUS_ID.equals(connectionId)) {
                findKey(state, connectionId);
            }
            var roles = new ArrayList<>(state.roles());
            var existing = roles.stream().filter(role -> role.id().equals(id)).findFirst();
            if (existing.isPresent()) {
                roles.set(roles.indexOf(existing.get()), updated);
            } else {
                roles.add(updated);
            }
            return new LlmStore.State(state.hostId(), state.chatGpt(), state.keys(), roles);
        });
        return updated;
    }

    void deleteRole(UUID id) {
        store.update(state -> {
            var roles = state.roles().stream().filter(role -> !role.id().equals(id)).toList();
            if (roles.size() == state.roles().size()) {
                throw roleNotFound();
            }
            return new LlmStore.State(state.hostId(), state.chatGpt(), state.keys(), roles);
        });
    }

    Role role(UUID id) {
        return store.snapshot().roles().stream().filter(role -> role.id().equals(id)).findFirst()
            .orElseThrow(LlmSettings::roleNotFound);
    }

    Credential credential(String connection) {
        if (connection == null) {
            throw new LlmProblem(HttpStatus.CONFLICT, "connection_required", "Выбери подключение и модель для агента.");
        }
        if (PLUS_ID.equals(connection)) {
            return new Credential(Kind.CHATGPT_PLUS, chatGptToken());
        }
        return new Credential(Kind.OPENAI_API_KEY, findKey(store.snapshot(), connection).secret());
    }

    private synchronized String chatGptToken() {
        if (pendingRefresh != null) {
            var unsaved = pendingRefresh;
            store.update(state -> new LlmStore.State(state.hostId(), unsaved, state.keys(), state.roles()));
            pendingRefresh = null;
        }
        var session = store.snapshot().chatGpt();
        if (!hasAccess(session)) {
            throw signInRequired();
        }
        if (session.expiresAt().isAfter(Instant.now().plus(REFRESH_MARGIN))) {
            return session.accessToken();
        }
        ChatGptOAuth.Session renewed;
        try {
            renewed = oauth.refresh(session);
        } catch (ChatGptOAuth.OAuthException error) {
            if (error.needsReconnect()) {
                store.update(state -> new LlmStore.State(state.hostId(), registrationOnly(session),
                    state.keys(), state.roles()));
                throw signInRequired();
            }
            throw refreshFailed();
        } catch (Exception error) {
            throw refreshFailed();
        }
        try {
            store.update(state -> new LlmStore.State(state.hostId(), renewed, state.keys(), state.roles()));
        } catch (LlmProblem problem) {
            // A rotated refresh token belongs to the new session even when saving it fails.
            pendingRefresh = renewed;
            throw problem;
        }
        return renewed.accessToken();
    }

    private static boolean hasAccess(ChatGptOAuth.Session session) {
        return session != null && session.accessToken() != null && session.refreshToken() != null;
    }

    private static ChatGptOAuth.Session registrationOnly(ChatGptOAuth.Session session) {
        return new ChatGptOAuth.Session(session.clientId(), session.subject(), null, null, null, Instant.EPOCH,
            session.consentRequired());
    }

    private static Connection view(LlmStore.ApiKey key) {
        return new Connection(key.id(), key.label(), Kind.OPENAI_API_KEY, true);
    }

    private static LlmStore.ApiKey findKey(LlmStore.State state, String id) {
        return state.keys().stream().filter(key -> key.id().equals(id)).findFirst()
            .orElseThrow(LlmSettings::connectionNotFound);
    }

    static String text(String value, int maxLength, String failure) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw LlmProblem.invalid(failure);
        }
        return value.strip();
    }

    private static LlmProblem connectionNotFound() {
        return new LlmProblem(HttpStatus.NOT_FOUND, "connection_not_found", "Подключение не найдено.");
    }

    private static LlmProblem roleNotFound() {
        return new LlmProblem(HttpStatus.NOT_FOUND, "role_not_found", "Агент не найден.");
    }

    private static LlmProblem signInRequired() {
        return new LlmProblem(HttpStatus.CONFLICT, "chatgpt_sign_in_required", "Подключи ChatGPT Plus в настройках.");
    }

    private static LlmProblem refreshFailed() {
        return new LlmProblem(HttpStatus.BAD_GATEWAY, "oauth_failed", "Не удалось обновить сессию ChatGPT.");
    }
}
