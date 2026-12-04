package dev.graphharness;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "harness.api.token=test-token"
)
class HealthEndpointTest {
    @LocalServerPort
    private int port;

    @Test
    void reportsReadyForTheApplicationToken() throws IOException, InterruptedException {
        var request = healthRequest().header("Authorization", "Bearer test-token").build();

        var response = send(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"ok\"}");
    }

    @Test
    void rejectsMissingOrWrongTokens() throws IOException, InterruptedException {
        assertThat(send(healthRequest().build()).statusCode()).isEqualTo(401);
        assertThat(send(healthRequest().header("Authorization", "Bearer wrong").build()).statusCode())
            .isEqualTo(401);
    }

    private HttpRequest.Builder healthRequest() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/health"));
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
