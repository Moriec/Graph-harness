package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=kernel-test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KernelEndpointTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    static Path databaseDirectory;
    @TempDir
    Path directories;
    @LocalServerPort
    int port;
    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> databaseDirectory.resolve("kernel.sqlite").toString());
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void removingRepositoryDetachesItUntilItsFolderIsOpenedAgain() throws Exception {
        String project = open("removable");
        String route = projectPath(project);
        saveGraph(project);
        Path folder = directories.resolve("removable");
        Files.writeString(folder.resolve("working.txt"), "unsaved work");
        var snapshot = request("GET", route + "/snapshot", null, 200);
        var unauthorized = HttpRequest.newBuilder(uri(route)).DELETE().build();
        assertThat(client.send(unauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        Path moved = Files.move(folder, directories.resolve("temporarily-away"));
        var deleted = client.send(authenticated(route).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(deleted.statusCode()).isEqualTo(204);
        assertThat(deleted.body()).isEmpty();
        assertThat(request("GET", "/projects", null, 200).findValuesAsString("id")).doesNotContain(project);
        request("GET", route + "/snapshot", null, 404);
        request("PUT", route + "/graph", """
            {"commandId":"late","expectedRevision":1,"agents":[],"links":[]}
            """, 404);
        assertThat(Files.readString(moved.resolve("working.txt"))).isEqualTo("unsaved work");
        assertThat(moved.resolve(".git/HEAD")).isRegularFile();
        Files.move(moved, folder);
        assertThat(open("removable")).isEqualTo(project);
        assertThat(request("GET", route + "/snapshot", null, 200)).isEqualTo(snapshot);
        String personal = request("POST", "/personal", null, 200).path("id").asString();
        request("DELETE", projectPath(personal), null, 409);
        request("DELETE", projectPath("absent"), null, 404);
    }

    @Test
    void removalWaitsForAnActiveBoardLease() throws Exception {
        String project = open("busy");
        saveGraph(project);
        String route = projectPath(project);
        var run = request("POST", route + "/runs", """
            {"commandId":"busy-run","goal":"work","criteria":[]}
            """, 201);
        String work = route + "/sessions/" + run.path("entrySessionId").asString() + "/work";
        var lease = request("POST", work + "/begin", "{\"commandId\":\"reserve\"}", 200);
        assertThat(request("DELETE", route, null, 409).path("code").asString()).isEqualTo("project_busy");
        request("POST", work + "/finish", """
            {"commandId":"finish","leaseId":"%s","nextState":"waiting"}
            """.formatted(lease.path("leaseId").asString()), 200);
        request("DELETE", route, null, 204);
        request("DELETE", route, null, 204);
        request("GET", work, null, 404);
    }

    @Test
    void versionedDocumentsAreAuthenticatedAndProjectScoped() throws Exception {
        String first = projectPath(open("documents"));
        String second = projectPath(open("other-documents"));
        var unauthorized = HttpRequest.newBuilder(uri(first + "/documents")).GET().build();
        assertThat(client.send(unauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        var catalog = request("GET", first + "/documents", null, 200);
        String edit = JSON.createObjectNode().put("expectedRevision", catalog.path("revision").stringValue())
            .put("expectedBranch", catalog.path("branch").stringValue()).put("content", "Rules").toString();
        request("PUT", first + "/document", edit, 200);
        assertThat(request("GET", first + "/document", null, 200).path("content").stringValue()).isEqualTo("Rules");
        assertThat(request("GET", second + "/document", null, 200).path("content").isNull()).isTrue();
        request("PUT", first + "/document", edit, 409);
        request("GET", first + "/document?skill=..", null, 400);
    }

    @Test
    void servesScopedSnapshotAndIdempotentWritesThroughAuthenticatedApi() throws Exception {
        assertThat(client.send(HttpRequest.newBuilder(uri("/personal")).POST(HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        String project = open("first");
        String other = open("second");
        assertThat(project).isNotEqualTo(other);
        assertThat(open("first")).isEqualTo(project);
        assertThat(request("GET", "/projects", null, 200).findValuesAsString("id"))
            .contains(project, other);

        var snapshot = request("GET", projectPath(project) + "/snapshot", null, 200);
        assertThat(snapshot.path("graph").path("revision").longValue()).isZero();
        String cursor = snapshot.path("cursor").stringValue();
        saveGraph(project);
        saveGraph(other);

        String body = """
            {"commandId":"start","goal":"Fix the form","criteria":["Only one submission"]}
            """;
        var firstRun = request("POST", projectPath(project) + "/runs", body, 201);
        var secondRun = request("POST", projectPath(other) + "/runs", body, 201);
        assertThat(firstRun.path("id")).isNotEqualTo(secondRun.path("id"));
        assertThat(request("POST", projectPath(project) + "/runs", body, 201)).isEqualTo(firstRun);
        var conflict = request("POST", projectPath(project) + "/runs", body.replace("Fix the form", "Other goal"), 409);
        assertThat(conflict.path("code").stringValue()).isEqualTo("command_id_conflict");

        String id = firstRun.path("id").stringValue();
        assertThat(request("GET", projectPath(project) + "/runs/" + id, null, 200)).isEqualTo(firstRun);
        request("GET", projectPath(other) + "/runs/" + id, null, 404);
        var saved = request("GET", projectPath(project) + "/snapshot", null, 200);
        assertThat(saved.path("sessions").get(0).path("id")).isEqualTo(firstRun.path("entrySessionId"));
        var events = request("GET", projectPath(project) + "/events?after=" + cursor, null, 200);
        assertThat(events.path("events").findValuesAsString("type")).containsExactly("graph.saved", "run.started");
        assertThat(events.path("nextCursor")).isEqualTo(saved.path("cursor"));
        assertThat(request("GET", projectPath(other) + "/events?after=" + cursor, null, 410)
            .path("code").stringValue()).isEqualTo("cursor_unavailable");
    }

    @Test
    void deletesOnlyAnAuthenticatedPersonalConversationAndSupportsInlineSkip() throws Exception {
        var personal = request("POST", "/personal", null, 200);
        String project = projectPath(personal.path("id").asString());
        String chat = request("POST", project + "/personal-sessions", """
            {"commandId":"delete-endpoint-chat"}
            """, 201).path("id").asString();
        String route = project + "/sessions/" + chat;
        String message = request("POST", route + "/messages", """
            {"commandId":"delete-endpoint-message","role":"user","text":"a note"}
            """, 201).path("id").asString();
        String proposal = request("POST", route + "/memory/proposals", """
            {"commandId":"delete-endpoint-proposal","messageId":"%s","kind":"finding","text":"a note"}
            """.formatted(message), 200).path("id").asString();
        var delete = """
            {"commandId":"delete-endpoint","forgetMemoryIds":[]}
            """;
        var unauthorized = HttpRequest.newBuilder(uri(route + "/delete")).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(delete)).build();
        assertThat(client.send(unauthorized, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        request("POST", route + "/memory/proposals/" + proposal + "/skip", null, 204);
        assertThat(request("GET", route + "/memory/proposals", null, 200).size()).isZero();
        assertThat(request("GET", route + "/memory/saved", null, 200).size()).isZero();
        var result = request("POST", route + "/delete", delete, 200);
        assertThat(result.path("deletedSessionId").asString()).isEqualTo(chat);
        assertThat(result.path("personalSessionId")).isEqualTo(personal.path("personalSessionId"));
        request("GET", route + "/messages", null, 404);
        var repository = open("guard-delete");
        saveGraph(repository);
        var run = request("POST", projectPath(repository) + "/runs", """
            {"commandId":"protected-run","goal":"keep this","criteria":[]}
            """, 201);
        var runRoute = projectPath(repository) + "/sessions/" + run.path("entrySessionId").asString();
        request("POST", runRoute + "/delete", delete, 404);
        request("GET", runRoute + "/messages", null, 200);
    }

    @Test
    void registersOwnerBudgetsForPersonalProjectsAndExactRepositoryRuns() throws Exception {
        String budget = "/gateway-usage/budget";
        String personal = request("POST", "/personal", null, 200).path("id").stringValue();
        var unauthenticated = HttpRequest.newBuilder(uri(budget + "?projectId=" + personal)).GET().build();
        assertThat(client.send(unauthenticated, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        request("GET", budget + "?projectId=" + personal, null, 204);
        String personalPolicy = """
            {"projectId":"%s","runId":null,"expectedVersion":0,"tokenLimit":0,"moneyLimit":null}
            """.formatted(personal);
        assertThat(request("PUT", budget, personalPolicy, 200).path("version").intValue()).isEqualTo(1);
        assertThat(request("GET", budget + "?projectId=" + personal, null, 200).path("remaining").path("tokens").intValue()).isZero();
        assertThat(request("PUT", budget, personalPolicy, 409).path("code").stringValue()).isEqualTo("budget_version_conflict");
        var repository = open("budget-repository");
        saveGraph(repository);
        String run = request("POST", projectPath(repository) + "/runs", """
            {"commandId":"budget-run","goal":"Budget fixture","criteria":[]}
            """, 201).path("id").stringValue();
        request("GET", budget + "?projectId=" + personal + "&runId=" + run, null, 404);
        request("GET", budget + "?projectId=" + repository + "&runId=" + run, null, 204);
        String runPolicy = """
            {"projectId":"%s","runId":"%s","expectedVersion":0,"tokenLimit":null,"moneyLimit":null}
            """.formatted(repository, run);
        request("PUT", budget, runPolicy, 200);
        assertThat(request("GET", budget + "?projectId=" + repository + "&runId=" + run, null, 200)
            .path("policy").path("tokenLimit").isNull()).isTrue();
        String scope = budget + "?projectId=" + repository + "&runId=" + run;
        var policy = (tools.jackson.databind.node.ObjectNode) JSON.readTree(runPolicy);
        policy.put("expectedVersion", 1).put("callLimit", 12);
        request("PUT", budget, policy.toString(), 200);
        var limited = request("GET", scope, null, 200);
        assertThat(limited.at("/policy/callLimit").intValue()).isEqualTo(12);
        assertThat(limited.at("/remaining/calls").intValue()).isEqualTo(12);
        policy.put("expectedVersion", 2).put("tokenLimit", 600);
        policy.remove("callLimit");
        request("PUT", budget, policy.toString(), 200);
        assertThat(request("GET", scope, null, 200).at("/policy/callLimit").intValue()).isEqualTo(12);
        policy.put("expectedVersion", 3).put("callLimit", -1);
        request("PUT", budget, policy.toString(), 400);
        policy.put("callLimit", 12.5);
        request("PUT", budget, policy.toString(), 400);
        policy.putNull("callLimit");
        request("PUT", budget, policy.toString(), 200);
        assertThat(request("GET", scope, null, 200).at("/policy/callLimit").isNull()).isTrue();
        request("GET", "/gateway-usage/calls?projectId=" + repository, null, 200);
    }

    @Test
    void usageSummaryReadsLegacyAndCurrentQuotaRowsWithoutLosingAccounting() throws Exception {
        String project = open("legacy-quota");
        var store = new KernelStore(databaseDirectory.resolve("kernel.sqlite"));
        var accounting = new GatewayAccounting(store);
        var observed = Instant.parse("2026-12-01T10:00:00Z");
        String connectionId = "quota-fixture";
        accounting.register(new GatewayAccounting.BudgetPolicy(project, null, 0, 1000L, null));
        accounting.putRoute(new GatewayAccounting.RoutePolicy(connectionId, "current-model", observed, 100, null));

        String legacy = """
            {
              "invocation": {"requestId":"legacy-quota-call","projectId":"%s",
                             "connectionId":"quota-fixture","model":"legacy-model"},
              "fingerprint":"fixture", "observedAt":"2026-12-01T10:00:00Z", "state":"reply",
              "tokenReservation":100,
              "measurement":{
                "state":"reply","dispatch":"sent","inputTokens":80,"cachedInputTokens":15,"outputTokens":20,
                "quotas":[{"scope":"fixture-legacy","window":"minute","unit":"requests","remaining":7,
                           "observedAt":"2026-12-01T10:00:00Z","resetsAt":"2026-12-01T10:01:00Z"}]
              }
            }
            """.formatted(project);
        store.database().write(connection -> {
            KernelDatabase.execute(connection, "INSERT INTO gateway_calls VALUES (?, ?, ?, ?, ?)",
                "legacy-quota-call", project, null, connectionId, legacy);
            return null;
        });
        String summary = "/observability/summary?projectId=" + project + "&connectionId=" + connectionId;
        assertThat(request("GET", summary, null, 200).path("summary").path("calls").intValue()).isEqualTo(1);

        var current = accounting.reserve(new GatewayAccounting.Invocation("current-quota-call", project, null, null, null,
            connectionId, "current-model"), "fixture-current", 20, observed.plusSeconds(5));
        accounting.finish(current, new GatewayAccounting.Measurement("reply", "sent", 30L, 5L, 10L,
            List.of(new GatewayAccounting.ObservedQuota("fixture-current", null, "credits", BigDecimal.TEN,
                observed.plusSeconds(5), null))));
        var usage = request("GET", summary, null, 200).path("summary");
        assertThat(usage.path("calls").intValue()).isEqualTo(2);
        assertThat(usage.path("usage").path("inputTokens").intValue()).isEqualTo(110);
        assertThat(usage.path("usage").path("cachedInputTokens").intValue()).isEqualTo(20);
        assertThat(usage.path("usage").path("outputTokens").intValue()).isEqualTo(30);
        assertThat(usage.path("providerQuotas").findValuesAsString("scope"))
            .containsExactlyInAnyOrder("fixture-legacy", "fixture-current");

        var budget = request("GET", "/gateway-usage/budget?projectId=" + project, null, 200);
        assertThat(budget.path("remaining").path("tokens").intValue()).isEqualTo(860);
        String saved = store.database().read(connection -> KernelDatabase.one(connection,
            "SELECT content FROM gateway_calls WHERE request_id = ?", row -> row.getString(1), "legacy-quota-call"));
        assertThat(saved).isEqualTo(legacy);

        var billed = request("PUT", "/gateway-usage/calls/legacy-quota-call/billing", """
            {"currency":"USD","amountMicros":250000,"source":"fixture receipt","kind":"billed"}
            """, 200);
        assertThat(billed.path("measurement").path("observedQuotas").get(0).path("remaining").intValue()).isEqualTo(7);
        assertThat(billed.path("measurement").path("observedQuotas").get(0).path("resetsAt").asString())
            .isEqualTo("2026-12-01T10:01:00Z");
        assertThat(billed.path("charge").path("amountMicros").intValue()).isEqualTo(250000);
        var persisted = store.database().read(connection -> KernelDatabase.one(connection,
            "SELECT content FROM gateway_calls WHERE request_id = ?", row -> JSON.readTree(row.getString(1)),
            "legacy-quota-call"));
        assertThat(persisted.path("measurement").has("quotas")).isFalse();
        assertThat(persisted.path("measurement").path("observedQuotas"))
            .isEqualTo(billed.path("measurement").path("observedQuotas"));
        var updated = request("GET", summary, null, 200).path("summary");
        assertThat(updated.path("money").get(0).path("amount").decimalValue()).isEqualByComparingTo("0.25");
    }

    @Test
    void personalSessionKeepsTheSameIdAndHistoryForBothClients() throws Exception {
        var telegram = request("POST", "/personal", null, 200);
        var electron = request("POST", "/personal", null, 200);
        assertThat(electron).isEqualTo(telegram);
        String id = telegram.path("id").stringValue();
        String session = telegram.path("personalSessionId").stringValue();
        String messages = projectPath(id) + "/sessions/" + session + "/messages";
        var append = """
            {"commandId":"personal-telegram","role":"user","text":"Telegram"}
            """;
        assertThat(request("POST", messages, append, 201)).isEqualTo(request("POST", messages, append, 201));
        request("POST", messages, """
            {"commandId":"personal-electron","role":"user","text":"Electron"}
            """, 201);
        assertThat(request("GET", messages, null, 200).findValuesAsString("text")).contains("Telegram", "Electron");
        assertThat(request("GET", projectPath(id) + "/snapshot", null, 200).path("graph").path("agents").size())
            .isEqualTo(1);
        request("GET", projectPath(open("repository")) + "/sessions/" + session + "/messages", null, 404);
    }

    @Test
    void createsIsolatedRunlessPersonalSessionsAndReplaysCreation() throws Exception {
        var personal = request("POST", "/personal", null, 200);
        String project = projectPath(personal.path("id").asString());
        String command = """
            {"commandId":"separate-personal-chat"}
            """;
        var snapshot = request("GET", project + "/snapshot", null, 200);
        var created = request("POST", project + "/personal-sessions", command, 201);
        assertThat(created.path("id").asString()).isNotEqualTo(personal.path("personalSessionId").asString());
        assertThat(created.path("runId").isNull()).isTrue();
        assertThat(created.path("agentId")).isEqualTo(snapshot.path("graph").path("entryAgentId"));
        assertThat(request("POST", project + "/personal-sessions", command, 201)).isEqualTo(created);
        var updated = request("GET", project + "/snapshot", null, 200);
        assertThat(updated.path("runs")).isEqualTo(snapshot.path("runs"));
        assertThat(updated.path("sessions").size()).isEqualTo(snapshot.path("sessions").size() + 1);
        assertThat(updated.path("project")).isEqualTo(personal);
        String history = project + "/sessions/" + created.path("id").asString() + "/messages";
        assertThat(request("GET", history, null, 200).size()).isZero();
        request("POST", history, """
            {"commandId":"private-chat-message","role":"user","text":"Only in the new chat"}
            """, 201);
        assertThat(request("GET", project + "/sessions/" + personal.path("personalSessionId").asString()
            + "/messages", null, 200).findValuesAsString("text")).doesNotContain("Only in the new chat");
        request("POST", projectPath(open("repository-no-personal")) + "/personal-sessions", command, 400);
    }

    @Test
    void streamsLiveEventsAndResumesFromLastEventId() throws Exception {
        String project = open("stream");
        String other = open("stream-other");
        String initial = request("GET", projectPath(project) + "/snapshot", null, 200).path("cursor").stringValue();
        var stream = client.send(authenticated(projectPath(project) + "/events/stream?after=" + initial)
            .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(stream.statusCode()).isEqualTo(200);
        String delivered;
        try (var reader = new BufferedReader(new InputStreamReader(stream.body()))) {
            saveGraph(other);
            saveGraph(project);
            var first = nextEvent(reader);
            assertThat(first).contains("event:graph.saved").noneMatch(line -> line.contains(other));
            delivered = first.stream().filter(line -> line.startsWith("id:")).findFirst().orElseThrow().substring(3);
        }

        request("POST", projectPath(project) + "/runs", "{\"commandId\":\"stream-run\",\"goal\":\"Work\"}", 201);
        var reconnected = client.send(authenticated(projectPath(project) + "/events/stream?after=" + initial)
            .header("Accept", "text/event-stream").header("Last-Event-ID", delivered).GET().build(),
            HttpResponse.BodyHandlers.ofInputStream());
        assertThat(reconnected.statusCode()).isEqualTo(200);
        try (var reader = new BufferedReader(new InputStreamReader(reconnected.body()))) {
            assertThat(nextEvent(reader)).contains("event:run.started");
        }

        var foreign = client.send(authenticated(projectPath(other) + "/events/stream?after=" + delivered)
            .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(foreign.statusCode()).isEqualTo(410);
        assertThat(JSON.readTree(foreign.body()).path("code").stringValue()).isEqualTo("cursor_unavailable");
    }

    @Test
    void tracksLayoutWithoutChangingGraphRevisionAndAllowsIndependentSessionsInOneRun() throws Exception {
        String project = open("layout");
        saveGraph(project);
        String path = projectPath(project);
        request("PUT", path + "/layout/entry", "{\"commandId\":\"layout\",\"x\":4,\"y\":9}", 200);
        var opened = request("POST", path + "/runs", "{\"commandId\":\"run\",\"goal\":\"Work\"}", 201);
        String run = opened.path("id").stringValue();
        var separate = request("POST", path + "/runs/" + run + "/sessions",
            "{\"commandId\":\"session\",\"agentId\":\"entry\"}", 201);
        assertThat(separate.path("id")).isNotEqualTo(opened.path("entrySessionId"));
        var snapshot = request("GET", path + "/snapshot", null, 200);
        assertThat(snapshot.path("graph").path("revision").longValue()).isEqualTo(1);
        assertThat(snapshot.path("graph").path("agents").get(0).has("x")).isFalse();
        assertThat(snapshot.path("layout").get(0).path("x").doubleValue()).isEqualTo(4);
        assertThat(snapshot.path("sessions").size()).isEqualTo(2);
        String other = open("layout-other");
        saveGraph(other);
        request("POST", projectPath(other) + "/runs/" + run + "/sessions",
            "{\"commandId\":\"foreign\",\"agentId\":\"entry\"}", 404);

        request("PUT", path + "/graph", """
            {"commandId":"remove","expectedRevision":1,"agents":[],"links":[]}
            """, 200);
        var changed = request("GET", path + "/snapshot", null, 200);
        assertThat(changed.path("layout").size()).isZero();
        assertThat(changed.path("sessions").size()).isEqualTo(2);
    }

    private static java.util.List<String> nextEvent(BufferedReader reader) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> {
                var event = new java.util.ArrayList<String>();
                for (String line; (line = reader.readLine()) != null; ) {
                    if (line.isEmpty() && !event.isEmpty()) {
                        return event;
                    }
                    if (!line.isEmpty() && !line.startsWith(":")) {
                        event.add(line);
                    }
                }
                return event;
            });
            return pending.get(5, TimeUnit.SECONDS);
        }
    }

    private String open(String name) throws Exception {
        Path path = directories.resolve(name);
        if (Files.notExists(path)) {
            KernelStoreTest.initGit(Files.createDirectory(path));
        }
        String body = JSON.createObjectNode().put("directory", path.toString()).toString();
        return request("POST", "/projects", body, 200).path("id").stringValue();
    }

    private void saveGraph(String project) throws Exception {
        request("PUT", projectPath(project) + "/graph", """
            {"commandId":"graph","expectedRevision":0,"entryAgentId":"entry",
             "agents":[{"id":"entry","name":"Dispatcher"}],"links":[]}
            """, 200);
    }

    private JsonNode request(String method, String path, String body, int expectedStatus) throws Exception {
        var response = client.send(authenticated(path).header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expectedStatus);
        return JSON.readTree(response.body());
    }

    private HttpRequest.Builder authenticated(String path) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(8))
            .header("Authorization", "Bearer kernel-test");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + "/api/v1/kernel" + path);
    }

    private static String projectPath(String project) {
        return "/projects/" + project;
    }
}
