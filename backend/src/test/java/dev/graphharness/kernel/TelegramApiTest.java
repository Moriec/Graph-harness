package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class TelegramApiTest {
    @Test
    void longPollUsesOffsetAndParsesScopedReplies() throws Exception {
        var request = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/bot123456:test-token/getUpdates", exchange -> {
                request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                    {"ok":true,"result":[{"update_id":10,"message":{"message_id":88,"chat":{"id":100,"type":"private"},
                     "from":{"id":111},"reply_to_message":{"message_id":87},"text":"Reply"}}]}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                try (var stream = exchange.getResponseBody()) {
                    stream.write(response);
                }
            });
            server.start();
            try (var api = new TelegramApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "123456:test-token")) {
                assertThat(api.updates(10)).containsExactly(new OwnerChannel.Incoming(10, 100, 111, 87L, "Reply", true));
                var recorded = new JsonMapper().readTree(request.get());
                assertThat(recorded.path("offset").asLong()).isEqualTo(10);
                assertThat(recorded.path("timeout").asInt()).isPositive();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void botApiRateLimitRetainsTheRetryDelayWithoutLeakingTheToken() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/bot123456:test-token/sendMessage", exchange -> {
                byte[] response = """
                    {"ok":false,"error_code":429,"parameters":{"retry_after":2}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, response.length);
                try (var stream = exchange.getResponseBody()) {
                    stream.write(response);
                }
            });
            server.start();
            try (var api = new TelegramApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "123456:test-token")) {
                assertThatThrownBy(() -> api.send(100, "Hello")).isInstanceOfSatisfying(TelegramApi.Failure.class, failure -> {
                    assertThat(failure.getMessage()).doesNotContain("test-token");
                    assertThat(failure.retrySeconds()).isEqualTo(2);
                });
            }
        } finally {
            server.stop(0);
        }
    }
}
