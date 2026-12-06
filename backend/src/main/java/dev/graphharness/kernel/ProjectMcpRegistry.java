package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Owner registrations in the service database, plus project grants from the operator's file. */
final class ProjectMcpRegistry {
    record Endpoint(String id, String url) {
        URI uri() {
            if (id == null || !id.matches("[a-z][a-z0-9]{0,15}"))
                throw KernelProblem.invalid("ID MCP должен содержать от 1 до 16 строчных латинских букв и цифр и начинаться с буквы.");
            try {
                var value = URI.create(url == null ? "" : url);
                if ("http".equals(value.getScheme()) && "127.0.0.1".equals(value.getHost())
                        && value.getPort() > 0 && value.getPort() <= 65535
                        && value.getRawUserInfo() == null && value.getRawQuery() == null
                        && value.getRawFragment() == null && !value.getRawPath().startsWith("//"))
                    return value;
            } catch (IllegalArgumentException ignored) {
                // Both malformed URLs and disallowed destinations receive the same actionable message.
            }
            throw KernelProblem.invalid("Укажите URL MCP вида http://127.0.0.1:порт/путь без параметров и учётных данных.");
        }
    }

    private record Configured(String url, List<String> projects) {}
    private final Map<String, Configured> configured;
    private final Supplier<KernelDatabase> database;

    ProjectMcpRegistry(Path configuration, Supplier<KernelDatabase> database) {
        this.database = database;
        try {
            configured = configuration == null ? Map.of() : Map.copyOf(new JsonMapper()
                    .readValue(Files.readString(configuration), new TypeReference<Map<String, Configured>>() {}));
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot read registered MCP servers", failure);
        }
        configured.forEach((id, server) -> {
            new Endpoint(id, server.url()).uri();
            if (server.projects() == null) throw new IllegalArgumentException("Invalid MCP registration");
        });
    }

    List<Endpoint> servers(String project) {
        return database.get().read(c -> {
            KernelStore.project(c, project);
            var endpoints = new TreeMap<String, Endpoint>();
            for (var endpoint : list(c, "SELECT id, url FROM project_mcp_servers WHERE project_id=?",
                    row -> new Endpoint(row.getString(1), row.getString(2)), project))
                endpoints.put(endpoint.id(), endpoint);
            configured.forEach((id, server) -> {
                if (server.projects().contains(project)) endpoints.put(id, new Endpoint(id, server.url()));
            });
            return List.copyOf(endpoints.values());
        });
    }

    Endpoint lookup(String project, String id) {
        return database.get().read(c -> lookup(c, project, id));
    }

    private Endpoint lookup(Connection c, String project, String id) throws SQLException {
        var external = configured.get(id);
        if (external != null && external.projects().contains(project)) return new Endpoint(id, external.url());
        return stored(c, project, id);
    }

    Endpoint projectEndpoint(String project, String id) {
        return database.get().read(c -> {
            KernelStore.project(c, project);
            return lookup(c, project, id);
        });
    }

    void checkRegistration(String project, Endpoint endpoint) {
        endpoint.uri();
        var existing = projectEndpoint(project, endpoint.id());
        if (existing != null) requireSame(existing, endpoint);
    }

    void save(String project, Endpoint endpoint) {
        var external = configured.get(endpoint.id());
        if (external != null && external.projects().contains(project)) {
            requireSame(new Endpoint(endpoint.id(), external.url()), endpoint);
            return;
        }
        database.get().write(c -> {
            KernelStore.project(c, project);
            execute(c, "INSERT INTO project_mcp_servers(project_id,id,url) VALUES(?,?,?) ON CONFLICT(project_id,id) DO NOTHING",
                    project, endpoint.id(), endpoint.url());
            requireSame(stored(c, project, endpoint.id()), endpoint);
            return null;
        });
    }

    private static Endpoint stored(Connection c, String project, String id) throws SQLException {
        return one(c, "SELECT url FROM project_mcp_servers WHERE project_id=? AND id=?",
                row -> new Endpoint(id, row.getString(1)), project, id);
    }

    private static void requireSame(Endpoint existing, Endpoint requested) {
        if (!existing.equals(requested))
            throw KernelProblem.conflict("mcp_id_conflict", "Этот ID MCP уже связан с другим URL в проекте.");
    }
}
