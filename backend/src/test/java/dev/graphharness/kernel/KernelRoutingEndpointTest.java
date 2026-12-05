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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=routing-test")
class KernelRoutingEndpointTest {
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
        registry.add("HARNESS_KERNEL_DB_FILE", () -> databaseDirectory.resolve("routing.sqlite").toString());
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void publishesLivePeersAndRoutesQuestionsAndPersonalTransfersThroughTheApi() throws Exception {
        Path repository = Files.createDirectory(directories.resolve("project"));
        KernelStoreTest.initGit(repository);
        var project = send("POST", "/projects", "{\"directory\":" + JSON.writeValueAsString(repository.toString()) + "}", 200);
        String projectId = project.path("id").asString();
        String path = "/projects/" + projectId;
        send("PUT", path + "/graph", """
            {"commandId":"graph","expectedRevision":0,"entryAgentId":"entry",
             "agents":[{"id":"entry","name":"Entry"},{"id":"worker","name":"Worker"}],
             "links":[{"fromAgentId":"entry","toAgentId":"worker","permissions":["question","handoff"]}]}
            """, 200);
        var peers = send("GET", path + "/agents/entry/peers", null, 200);
        assertThat(peers.path("peers").findValuesAsString("agentId")).containsExactly("worker");

        var run = send("POST", path + "/runs", "{\"commandId\":\"run\",\"goal\":\"Verify the form\"}", 201);
        String origin = run.path("entrySessionId").asString();
        String conversation = path + "/runs/" + run.path("id").asString() + "/conversation";
        assertThat(send("GET", conversation, null, 200).path("sessionId").asString()).isEqualTo(origin);
        var question = send("POST", path + "/sessions/" + origin + "/questions", """
            {"commandId":"ask","targetAgentId":"worker","text":"Does it submit once?"}
            """, 201);
        String questionPath = path + "/questions/" + question.path("id").asString();
        assertThat(send("GET", questionPath, null, 200).path("status").asString()).isEqualTo("waiting");
        send("POST", questionPath + "/reply", """
            {"commandId":"reply","sessionId":"%s","text":"One submission"}
            """.formatted(question.path("answerSessionId").asString()), 200);
        assertThat(send("GET", path + "/sessions/" + origin + "/messages", null, 200).findValuesAsString("text"))
            .containsExactly("One submission");
        var handoff = send("POST", conversation + "/handoff", """
            {"commandId":"handoff","sessionId":"%s","toAgentId":"worker","reason":"Work specialization"}
            """.formatted(origin), 200);
        assertThat(handoff.path("agentId").asString()).isEqualTo("worker");
        assertThat(send("POST", conversation + "/messages", """
            {"commandId":"report","sessionId":"%s","text":"Result for the owner"}
            """.formatted(handoff.path("sessionId").asString()), 201).path("message").path("text").asString())
            .isEqualTo("Result for the owner");

        var personal = send("POST", "/personal", null, 200);
        String transfers = "/projects/" + personal.path("id").asString() + "/sessions/"
            + personal.path("personalSessionId").asString() + "/transfers";
        var transfer = send("POST", transfers, """
            {"commandId":"transfer","targetProjectId":"%s","text":"Ship the form","materials":["fixture"]}
            """.formatted(projectId), 201);
        assertThat(send("GET", transfers + "/" + transfer.path("taskId").asString(), null, 200)).isEqualTo(transfer);
        assertThat(send("GET", path + "/board", null, 200).path("tasks").findValuesAsString("id"))
            .containsExactly(transfer.path("taskId").asString());
    }

    private JsonNode send(String method, String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel" + path))
            .header("Authorization", "Bearer routing-test").header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(5))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }
}
