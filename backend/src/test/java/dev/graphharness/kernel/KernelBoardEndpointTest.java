package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=board-test")
class KernelBoardEndpointTest {
    private static final JsonMapper JSON = new JsonMapper();
    @TempDir
    static Path databaseDirectory;
    @TempDir
    Path directories;
    @LocalServerPort
    int port;
    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> databaseDirectory.resolve("board.sqlite").toString());
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void boardAndAgentShareTaskLifecycleAndJournal() throws Exception {
        Path repository = Files.createDirectory(directories.resolve("project"));
        KernelStoreTest.initGit(repository);
        var project = send("POST", "/projects", "{\"directory\":" + JSON.writeValueAsString(repository.toString()) + "}", 200);
        String path = "/projects/" + project.path("id").asString();
        send("PUT", path + "/graph", """
            {"commandId":"graph","expectedRevision":0,"entryAgentId":"entry",
             "agents":[{"id":"entry","name":"Entry"},{"id":"worker","name":"Worker","taskLimit":1}],
             "links":[{"fromAgentId":"entry","toAgentId":"worker","permissions":["task"]}]}
            """, 200);
        var run = send("POST", path + "/runs", "{\"commandId\":\"run\",\"goal\":\"Verify the form\"}", 201);
        var before = send("GET", path + "/board", null, 200);
        assertThat(before.path("tasks").size()).isZero();

        var open = send("POST", path + "/runs/" + run.path("id").asString() + "/tasks", """
            {"commandId":"publish","authorSessionId":"%s","title":"Run the form","expectedResult":"One submission",
             "targetAgentId":"worker"}
            """.formatted(run.path("entrySessionId").asString()), 201);
        assertThat(open.path("assigneeAgentId").isNull()).isTrue();
        String id = open.path("id").asString();
        assertThat(send("GET", path + "/agents/worker/next-work", null, 200).path("taskId").asString()).isEqualTo(id);

        var assigned = send("POST", path + "/tasks/" + id + "/claim",
            "{\"commandId\":\"accept\",\"agentId\":\"worker\"}", 200);
        String session = assigned.path("sessionId").asString();
        assertThat(send("GET", path + "/agents/worker/next-work", null, 200).path("sessionId").asString())
            .isEqualTo(session);

        var lease = send("POST", path + "/sessions/" + session + "/work/begin", "{\"commandId\":\"begin\"}", 200)
            .path("leaseId").asString();
        send("POST", path + "/sessions/" + session + "/work/finish",
            "{\"commandId\":\"wait\",\"nextState\":\"waiting\",\"leaseId\":\"" + lease + "\"}", 200);
        assertThat(send("GET", path + "/agents/worker/next-work", null, 200).path("kind").asString()).isEqualTo("idle");
        send("POST", path + "/sessions/" + session + "/work/resume", "{\"commandId\":\"resume\"}", 200);
        send("POST", path + "/tasks/" + id + "/complete",
            "{\"commandId\":\"complete\",\"sessionId\":\"" + session + "\",\"result\":\"Exactly one submission\"}", 200);

        var board = send("GET", path + "/board", null, 200);
        var card = board.path("tasks").get(0);
        assertThat(card.path("status").asString()).isEqualTo("completed");
        assertThat(card.path("result").asString()).isEqualTo("Exactly one submission");
        var events = send("GET", path + "/events?after=" + before.path("cursor").asString(), null, 200);
        assertThat(events.path("events").findValuesAsString("type")).containsSubsequence("task.opened",
            "task.claimed", "session.state_changed", "task.completed");
        assertThat(events.path("nextCursor")).isEqualTo(board.path("cursor"));

        var personal = send("POST", "/personal", null, 200);
        String personalPath = "/projects/" + personal.path("id").asString();
        assertThat(send("GET", personalPath + "/board", null, 200).path("tasks").size()).isZero();
        send("POST", personalPath + "/tasks/" + id + "/claim",
            "{\"commandId\":\"foreign\",\"agentId\":\"worker\"}", 404);
    }

    private JsonNode send(String method, String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel" + path))
            .header("Authorization", "Bearer board-test").header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(5))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }
}
