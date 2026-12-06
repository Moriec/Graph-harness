package dev.graphharness.kernel;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"harness.api.token=mini-local", "HARNESS_LLM_STORAGE_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
class TelegramMiniAppEndpointTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String TOKEN = "123456:mini-test-token";
    @TempDir static Path profile;
    @LocalServerPort int port;
    @Autowired OwnerChannel owner;
    @Autowired TelegramTokenCipher cipher;
    @Autowired KernelStore store;
    @Autowired KernelBoard board;
    @Autowired ComparisonStore comparisons;
    @Autowired CommandGate gate;
    @Autowired AcceptanceStore acceptance;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("HARNESS_KERNEL_DB_FILE", () -> profile.resolve("kernel.sqlite").toString());
        r.add("HARNESS_LLM_STORAGE_FILE", () -> profile.resolve("vault").toString());
        r.add("HARNESS_TELEGRAM_TOKEN_FILE", () -> "");
    }

    @Test
    void servesOnlyTheBoundOwnersActiveTaskAndItsOwnConversation() throws Exception {
        long issued = Instant.now().getEpochSecond() + 2;
        String valid = signed(TOKEN, 515L, issued);
        try (var http = HttpClient.newHttpClient()) {
            owner.configureBot(123456, "FirstFixture", cipher.sealTelegramToken(TOKEN), false);
            var unbound = post(http, "/miniapp/overview", Map.of("initData", valid));
            assertThat(unbound.statusCode()).isEqualTo(401);
            var binding = owner.newBinding();
            owner.receive(new OwnerChannel.Incoming(10, 515, 515, null, "/bind " + binding.code(), true));
            var repo = Files.createDirectory(profile.resolve("demo"));
            KernelStoreTest.initGit(repo);
            var project = store.openProject(repo.toString());
            store.saveGraph(project.id(), new KernelModels.SaveGraph("graph", 0L, "entry",
                List.of(JSON.readTree("{\"id\":\"entry\",\"name\":\"Writer\",\"taskLimit\":3}")), List.of()));
            var run = store.startRun(project.id(), new KernelModels.StartRun("run", "Verify demo", List.of(), null));
            var task = board.openTask(project.id(), run.id(), new KernelBoard.NewTask(
                "task", run.entrySessionId(), "Read this", "Answer", null, List.of()));
            store.appendMessage(project.id(), run.entrySessionId(), new KernelModels.AppendMessage("author-note", "user", "Author only"));
            var sibling = board.openTask(project.id(), run.id(), new KernelBoard.NewTask(
                "sibling", run.entrySessionId(), "Other task", "Separate answer", null, List.of()));
            var pending = JSON.readTree(post(http, "/miniapp/overview", Map.of("initData", valid)).body());
            assertThat(pending.path("tasks").size()).isEqualTo(2);
            for (var pendingTask : pending.path("tasks")) {
                assertThat(pendingTask.path("canOpen").asBoolean()).isFalse();
                assertThat(post(http, "/miniapp/conversation", Map.of("initData", valid, "projectId", project.id(),
                    "taskId", pendingTask.path("taskId").asString())).statusCode()).isEqualTo(404);
            }
            var assignment = board.claim(project.id(), task.id(), "claim", "entry");
            var otherAssignment = board.claim(project.id(), sibling.id(), "claim-sibling", "entry");
            assertThat(assignment.sessionId()).isNotEqualTo(otherAssignment.sessionId());
            store.appendMessage(project.id(), assignment.sessionId(), new KernelModels.AppendMessage("message", "user", "Demo message"));
            store.appendMessage(project.id(), otherAssignment.sessionId(), new KernelModels.AppendMessage("other-message", "user", "Sibling message"));
            comparisons.list(project.id());
            store.database().write(c -> {
                KernelDatabase.execute(c, "INSERT INTO comparison_run_graphs VALUES(?,?,?)",
                    project.id(), run.id(), """
                    {"revision":1,"entryAgentId":"entry","agents":[{"id":"entry","name":"Preset writer"}],"links":[]}
                    """);
                return null;
            });
            seedDecisions(project.id(), run.id());
            var overview = post(http, "/miniapp/overview", Map.of("initData", valid));
            assertThat(overview.statusCode()).as(overview.body()).isEqualTo(200);
            assertThat(overview.headers().firstValue("Cache-Control")).hasValue("no-store");
            var overviewData = JSON.readTree(overview.body());
            assertThat(overviewData.path("decisions").findValuesAsString("title")).containsExactly(
                "Разрешение на команду", "Применение патча · версия 2");
            assertThat(overviewData.path("decisions").findValuesAsString("goal")).containsOnly("Verify demo");
            var item = overviewData.path("tasks").get(1);
            assertThat(item.path("agentName").asString()).isEqualTo("Preset writer");
            assertThat(item.path("taskId").asString()).isEqualTo(task.id());
            assertThat(item.path("canOpen").asBoolean()).isTrue();
            assertThat(item.path("projectName").asString()).isEqualTo("demo");
            assertThat(overview.body()).doesNotContain(repo.toString(), run.entrySessionId(), TOKEN, "Demo message", "private script");
            var response = post(http, "/miniapp/conversation", Map.of("initData", valid, "projectId", project.id(), "taskId", task.id()));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).path("messages").findValuesAsString("text")).containsExactly("Demo message");
            assertThat(post(http, "/miniapp/conversation", Map.of("initData", valid, "projectId", store.openPersonal().id(),
                "taskId", task.id())).statusCode()).isEqualTo(404);
            store.database().write(c -> {
                for (int n = 0; n < 101; n++) {
                    KernelDatabase.execute(c, "INSERT INTO messages(project_id,session_id,content) VALUES (?,?,?)",
                        project.id(), assignment.sessionId(), JSON.writeValueAsString(new KernelModels.Message(
                            "page-" + n, "assistant", n == 100 ? "x".repeat(12_001) : "answer-" + n)));
                }
                return null;
            });
            var page = JSON.readTree(post(http, "/miniapp/conversation", Map.of(
                "initData", valid, "projectId", project.id(), "taskId", task.id())).body());
            assertThat(page.path("truncated").asBoolean()).isTrue();
            assertThat(page.path("messages").size()).isEqualTo(100);
            assertThat(page.path("messages").get(0).path("text").asString()).isEqualTo("answer-1");
            assertThat(page.path("messages").get(99).path("text").asString()).isEqualTo("x".repeat(12_000) + "…");
            store.removeProject(project.id());
            var hidden = JSON.readTree(post(http, "/miniapp/overview", Map.of("initData", valid)).body());
            assertThat(hidden.path("decisions").size()).isZero();
            assertThat(hidden.path("tasks").size()).isZero();
            var stale = Map.of("initData", valid, "projectId", project.id(), "taskId", task.id(),
                "text", "late message", "commandId", java.util.UUID.randomUUID().toString());
            assertThat(post(http, "/miniapp/conversation", stale).statusCode()).isEqualTo(404);
            assertThat(post(http, "/miniapp/message", stale).statusCode()).isEqualTo(404);
            assertThat(store.openProject(repo.toString())).isEqualTo(project);
            assertThat(JSON.readTree(post(http, "/miniapp/overview", Map.of("initData", valid)).body())).isEqualTo(overviewData);
            var otherRun = store.startRun(project.id(), new KernelModels.StartRun("other-run", "Other run", List.of(), null));
            store.database().write(c -> {
                KernelDatabase.execute(c, "UPDATE board_tasks SET session_id=? WHERE project_id=? AND id=?",
                    otherRun.entrySessionId(), project.id(), task.id());
                return null;
            });
            assertThat(post(http, "/miniapp/conversation", Map.of("initData", valid, "projectId", project.id(),
                "taskId", task.id())).statusCode()).isEqualTo(404);
            for (String invalid : List.of(signed(TOKEN, 516L, issued), signed(TOKEN, 515L, issued - 7200), signed(TOKEN, 515L, issued - 60),
                    signed(TOKEN, 515L, issued + 3600), signed("987654:other", 515L, issued), valid + "&user=other",
                    valid.replace("515", "616"), "", "mini-local")) {
                assertThat(post(http, "/miniapp/overview", Map.of("initData", invalid)).statusCode()).isEqualTo(401);
            }
            assertThat(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/projects"))
                .header("X-Telegram-Init-Data", valid).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);

            store.database().write(c -> {
                KernelDatabase.execute(c, "UPDATE telegram_bot SET id=?,sealed_token=?", 987654, cipherBytes("987654:other"));
                return null;
            });
            assertThat(post(http, "/miniapp/overview", Map.of("initData", valid)).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void publicEntryPointLoadsOnlyTheThreeApplicationAssets() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (String file : List.of("", "app.js", "style.css")) {
                var response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/miniapp/" + file))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).as(file).isEqualTo(200);
                assertThat(response.body()).isNotBlank();
                assertThat(response.headers().firstValue("Referrer-Policy")).hasValue("no-referrer");
            }
            assertThat(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/miniapp/overview"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer mini-local")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding()).statusCode())
                .isEqualTo(401);
            for (String suffix : List.of("overview", "conversation", "index.html", "not-a-resource")) {
                assertThat(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/miniapp/" + suffix))
                    .GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            }
        }
    }

    private void seedDecisions(String project, String run) {
        gate.currentPolicy(project);
        acceptance.ensureInstalled();
        store.database().write(c -> {
            KernelDatabase.execute(c, "INSERT INTO command_reviews VALUES (?,?,?,?,?,?)", project, "decision", "session",
                "decision", "entry", JSON.writeValueAsString(Map.of("state", "owner", "scope", Map.of("runId", run),
                    "operation", Map.of("script", "private script"))));
            KernelDatabase.execute(c, "INSERT INTO acceptance_runs VALUES (?,?,?)", project, run, """
                {"criteria":[{"version":1}],"patches":[{"version":2}],
                 "rounds":[{"id":"round2","state":"accepted","pair":{"patchVersion":2,"criteriaVersion":1}}]}
                """);
            return null;
        });
    }

    private byte[] cipherBytes(String token) {
        try { return cipher.sealTelegramToken(token); }
        catch (java.security.GeneralSecurityException error) { throw new AssertionError(error); }
    }

    private HttpResponse<String> post(HttpClient http, String path, Map<String, String> body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String signed(String token, long user, long issued) throws Exception {
        String userJson = "{\"id\":" + user + ",\"first_name\":\"A+B & C\"}";
        Mac signer = Mac.getInstance("HmacSHA256");
        signer.init(new SecretKeySpec("WebAppData".getBytes(UTF_8), "HmacSHA256"));
        signer.init(new SecretKeySpec(signer.doFinal(token.getBytes(UTF_8)), "HmacSHA256"));
        String hash = HexFormat.of().formatHex(signer.doFinal(("auth_date=" + issued + "\nquery_id=abc\nuser=" + userJson).getBytes(UTF_8)));
        return "user=" + URLEncoder.encode(userJson, UTF_8) + "&query_id=abc&hash=" + hash + "&auth_date=" + issued;
    }
}
