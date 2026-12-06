package dev.graphharness.llm;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public final class LlmSettings {
    static final String PLUS_ID = "chatgpt-plus";

    enum Kind { CHATGPT_PLUS, OPENAI_API_KEY, ANTHROPIC_API_KEY, GEMINI_API_KEY, ZAI_API_KEY }

    enum Provider {
        OPENAI("openai", Kind.OPENAI_API_KEY, List.of("gpt-6-luna", "gpt-5.4")),
        ANTHROPIC("anthropic", Kind.ANTHROPIC_API_KEY, List.of("claude-sonnet-5", "claude-opus-4-8")),
        GEMINI("gemini", Kind.GEMINI_API_KEY, List.of("gemini-3.8-flash", "gemini-3.1-pro-preview")),
        ZAI("zai", Kind.ZAI_API_KEY, List.of("glm-5.4", "glm-5.3", "glm-5.3-flash"));

        final String namespace;
        final Kind kind;
        final List<String> models;

        Provider(String namespace, Kind kind, List<String> models) {
            this.namespace = namespace;
            this.kind = kind;
            this.models = models;
        }
    }

    private static final List<String> PLUS_MODELS = List.of(
        "gpt-6.2-sol", "gpt-6.2-astra", "gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-sol", "gpt-6-astra", "gpt-6-luna"
    );

    record Connection(String id, String label, Kind kind, boolean connected) { }
    record Role(UUID id, String name, String connectionId, String model) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Model(String id, String label, List<String> reasoningEfforts, String defaultReasoningEffort) { }
    record Snapshot(List<Connection> connections, List<Role> roles, ChatGptDeviceSession.State oauth,
                    boolean storagePersistent, String storageMessage) { }
    record Target(Role role, Kind kind, String alias, ModelReasoning reasoning) { }

    private final LlmStore store;
    private final ChatGptDeviceSession device;
    private final ManagedLiteLlm proxy;

    LlmSettings(LlmStore store, ChatGptDeviceSession device, ManagedLiteLlm proxy) {
        this.store = store;
        this.device = device;
        this.proxy = proxy;
    }

    Snapshot snapshot() {
        var state = store.snapshot();
        return new Snapshot(connections(state), state.roles(), device.state(), store.persistent(), store.storageMessage());
    }

    private List<Connection> connections(LlmStore.State state) {
        var connections = new ArrayList<Connection>();
        connections.add(new Connection(PLUS_ID, "ChatGPT Plus", Kind.CHATGPT_PLUS, device.connected()));
        state.keys().forEach(key -> connections.add(view(key)));
        return List.copyOf(connections);
    }

    public boolean hasAvailableConnection(String id) {
        return PLUS_ID.equals(id) ? device.connected() : store.snapshot().keys().stream()
            .anyMatch(connection -> connection.id().equals(id));
    }

    public boolean hasAvailableModel(String connectionId, String model) {
        try {
            return models(connectionId).stream().anyMatch(candidate -> candidate.id().equals(model));
        } catch (LlmProblem missingConnection) {
            return false;
        }
    }

    public record TemplateModel(String connectionId, String model, List<String> efforts, String defaultEffort) {
        public String effort(String requested) {
            return efforts.contains(requested) ? requested : defaultEffort;
        }
    }

    public TemplateModel templateModel(String personalConnection, String personalModel) {
        var state = store.snapshot();
        var available = connections(state).stream().filter(Connection::connected).toList();
        for (var account : available) {
            if (account.id().equals(personalConnection) && models(state, account.id()).stream()
                    .anyMatch(model -> model.id().equals(personalModel))) {
                return templateModel(account, personalModel);
            }
        }
        for (var role : state.roles()) {
            for (var account : available) {
                if (account.id().equals(role.connectionId()) && role.model() != null) {
                    return templateModel(account, role.model());
                }
            }
        }
        return available.stream().findFirst().map(account -> {
            var catalog = models(state, account.id());
            var selected = catalog.stream().filter(model -> "gpt-6-luna".equals(model.id()))
                .findFirst().orElse(catalog.getFirst());
            return templateModel(account, selected.id());
        }).orElse(null);
    }

    private static TemplateModel templateModel(Connection account, String model) {
        var reasoning = ModelReasoning.forRoute(account.kind(), model);
        return new TemplateModel(account.id(), model, reasoning.levels(), reasoning.defaultLevel());
    }

    Connection addApiKey(String label, String rawKey, Provider provider) {
        if (provider == null) {
            throw LlmProblem.invalid("Выбери провайдера API-ключа.");
        }
        String name = text(label, 80, "Укажи название подключения.");
        String key = rawKey == null ? "" : rawKey.strip();
        if (!key.matches("[!-~]{8,512}") || key.startsWith("os.environ/")) {
            throw LlmProblem.invalid("Введи корректный API-ключ провайдера.");
        }
        var entry = new LlmStore.ApiKey(UUID.randomUUID().toString(), name, key, provider);
        store.update(state -> {
            var keys = new ArrayList<>(state.keys());
            keys.add(entry);
            return new LlmStore.State(state.hostId(), keys, state.roles());
        });
        return view(entry);
    }

    void removeConnection(String id) {
        if (PLUS_ID.equals(id)) {
            device.signOut(() -> { });
            return;
        }
        proxy.reset(() -> store.update(state -> {
            findKey(state, id);
            var keys = state.keys().stream().filter(key -> !key.id().equals(id)).toList();
            return new LlmStore.State(state.hostId(), keys, detachRoles(state.roles(), id));
        }));
    }

    void forgetChatGpt() {
        device.signOut(() -> store.update(state ->
            new LlmStore.State(state.hostId(), state.keys(), detachRoles(state.roles(), PLUS_ID))));
    }

    void startSignIn() {
        device.start();
    }

    void cancelSignIn() {
        device.cancel();
    }

    List<Model> models(String connectionId) {
        return models(store.snapshot(), connectionId);
    }

    private static List<Model> models(LlmStore.State state, String connectionId) {
        var provider = PLUS_ID.equals(connectionId) ? null : findKey(state, connectionId).provider();
        List<String> known = provider == null ? PLUS_MODELS : provider.models;
        Kind kind = provider == null ? Kind.CHATGPT_PLUS : provider.kind;
        return java.util.stream.Stream.concat(known.stream(), state.roles().stream()
            .filter(role -> connectionId.equals(role.connectionId())).map(Role::model))
            .distinct().map(name -> {
                var reasoning = ModelReasoning.forRoute(kind, name);
                return new Model(name, name, reasoning.levels().isEmpty() ? null : reasoning.levels(), reasoning.defaultLevel());
            }).toList();
    }

    Role saveRole(UUID id, String rawName, String connectionId, String rawModel) {
        String name = text(rawName, 80, "Укажи имя агента.");
        boolean configured = connectionId != null && !connectionId.isBlank();
        String model = configured ? text(rawModel, 160, "Выбери модель для подключения.") : null;
        if (model != null && !model.matches("[A-Za-z0-9][A-Za-z0-9._:-]*(/[A-Za-z0-9][A-Za-z0-9._:-]*)*")) {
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
            return new LlmStore.State(state.hostId(), state.keys(), roles);
        });
        return updated;
    }

    void deleteRole(UUID id) {
        store.update(state -> {
            var roles = state.roles().stream().filter(role -> !role.id().equals(id)).toList();
            if (roles.size() == state.roles().size()) {
                throw roleNotFound();
            }
            return new LlmStore.State(state.hostId(), state.keys(), roles);
        });
    }

    ManagedLiteLlm.Plan<Target> route(UUID id) {
        var state = store.snapshot();
        var selected = state.roles().stream().filter(role -> role.id().equals(id)).findFirst()
            .orElseThrow(LlmSettings::roleNotFound);
        return route(state, selected);
    }

    ManagedLiteLlm.Plan<Target> turnRoute(String connection, String model) {
        var state = store.snapshot();
        var configured = state.roles().stream().filter(role -> connection.equals(role.connectionId())
            && model.equals(role.model())).findFirst();
        if (configured.isPresent()) return route(state, configured.get());
        var known = PLUS_ID.equals(connection) ? PLUS_MODELS : findKey(state, connection).provider().models;
        if (!known.contains(model))
            throw new LlmProblem(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_route", "Unknown model for the selected connection.");
        var selected = new Role(new UUID(0,0), "kernel", connection, model);
        return route(state, selected);
    }

    private ManagedLiteLlm.Plan<Target> route(LlmStore.State state, Role selected) {
        if (selected.connectionId() == null) {
            throw new LlmProblem(HttpStatus.CONFLICT, "connection_required", "Выбери подключение и модель для агента.");
        }
        boolean plusConnected = device.connected();
        boolean plus = PLUS_ID.equals(selected.connectionId());
        if (plus && !plusConnected) {
            throw new LlmProblem(HttpStatus.CONFLICT, "chatgpt_sign_in_required", "Подключи ChatGPT Plus в настройках.");
        }
        Kind kind = plus ? Kind.CHATGPT_PLUS : findKey(state, selected.connectionId()).provider().kind;
        var deployments = java.util.stream.Stream.concat(state.roles().stream(), java.util.stream.Stream.of(selected))
            .filter(role -> role.connectionId() != null && (!PLUS_ID.equals(role.connectionId()) || plusConnected))
            .map(role -> deploy(state, role)).distinct().toList();
        return new ManagedLiteLlm.Plan<>(deployments,
            new Target(selected, kind, alias(selected), ModelReasoning.forRoute(kind, selected.model())));
    }

    private static ManagedLiteLlm.Deployment deploy(LlmStore.State state, Role role) {
        var profile = PLUS_ID.equals(role.connectionId()) ? null : findKey(state, role.connectionId());
        String namespace = profile == null ? "chatgpt" : profile.provider().namespace;
        String model = role.model();
        if (model.startsWith(namespace + "/")) {
            model = model.substring(namespace.length() + 1);
        }
        return new ManagedLiteLlm.Deployment(alias(role), namespace + "/" + model,
            profile == null ? null : profile.secret());
    }

    private static String alias(Role role) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var input = (role.connectionId() + "\n" + role.model()).getBytes(StandardCharsets.UTF_8);
            return "harness-" + HexFormat.of().formatHex(digest.digest(input));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static List<Role> detachRoles(List<Role> roles, String id) {
        return roles.stream().map(role -> id.equals(role.connectionId())
            ? new Role(role.id(), role.name(), null, null) : role).toList();
    }

    private static Connection view(LlmStore.ApiKey key) {
        return new Connection(key.id(), key.label(), key.provider().kind, true);
    }

    private static LlmStore.ApiKey findKey(LlmStore.State state, String id) {
        return state.keys().stream().filter(key -> key.id().equals(id)).findFirst()
            .orElseThrow(() -> new LlmProblem(HttpStatus.NOT_FOUND, "connection_not_found", "Подключение не найдено."));
    }

    static String text(String value, int maxLength, String failure) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw LlmProblem.invalid(failure);
        }
        return value.strip();
    }

    private static LlmProblem roleNotFound() {
        return new LlmProblem(HttpStatus.NOT_FOUND, "role_not_found", "Агент не найден.");
    }
}
