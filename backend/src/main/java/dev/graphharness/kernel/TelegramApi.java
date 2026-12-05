package dev.graphharness.kernel;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class TelegramApi implements AutoCloseable {
    private static final JsonMapper JSON = new JsonMapper();
    private final URI endpoint;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    TelegramApi(URI host, String token) {
        if (!token.matches("[0-9]{5,}:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid Telegram bot token");
        }
        endpoint = host.resolve("/bot" + token + "/");
    }

    List<OwnerChannel.Incoming> updates(long offset) throws InterruptedException {
        var updates = call("getUpdates", Map.of(
            "offset", offset, "timeout", 15, "limit", 30, "allowed_updates", List.of("message")));
        if (!updates.isArray()) {
            throw new Failure(0);
        }
        return updates.valueStream().map(update -> {
            var message = update.path("message");
            var chat = message.path("chat");
            var replyId = message.path("reply_to_message").path("message_id");
            return new OwnerChannel.Incoming(update.path("update_id").asLong(), chat.path("id").asLong(),
                message.path("from").path("id").asLong(), replyId.isIntegralNumber() ? replyId.asLong() : null, message.path("text").asString(null),
                "private".equals(chat.path("type").asString("")));
        }).toList();
    }

    long send(long chat, String text) throws InterruptedException {
        int count = text.codePointCount(0, text.length());
        String payload = count > 4_090 ? text.substring(0, text.offsetByCodePoints(0, 4_090)) + "…" : text;
        var result = call("sendMessage", Map.of("chat_id", chat, "text", payload));
        var messageId = result.path("message_id");
        if (!messageId.isIntegralNumber()) {
            throw new Failure(0);
        }
        return messageId.asLong();
    }

    private JsonNode call(String method, Map<String, ?> payload) throws InterruptedException {
        var request = HttpRequest.newBuilder(endpoint.resolve(method)).timeout(Duration.ofSeconds(25))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload))).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            var body = JSON.readTree(response.body());
            if (response.statusCode() == 429) {
                int delay = Math.max(1, Math.min(60, body.path("parameters").path("retry_after").asInt(1)));
                throw new Failure(delay);
            }
            if (response.statusCode() != 200 || !body.path("ok").asBoolean(false)) {
                throw new Failure(0);
            }
            return body.path("result");
        } catch (IOException | JacksonException exception) {
            // HTTP and JSON exceptions may contain the authenticated URL or response payload.
            throw new Failure(0);
        }
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    static final class Failure extends RuntimeException {
        private final int retrySeconds;

        Failure(int retrySeconds) {
            super("Telegram Bot API request failed");
            this.retrySeconds = retrySeconds;
        }

        int retrySeconds() {
            return retrySeconds;
        }
    }
}
