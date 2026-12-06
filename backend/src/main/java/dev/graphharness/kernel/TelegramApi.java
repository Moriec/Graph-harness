package dev.graphharness.kernel;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class TelegramApi implements AutoCloseable {
    private static final JsonMapper JSON = new JsonMapper();
    private volatile URI endpoint;
    private final HttpClient http;

    @Component
    static class Factory {
        TelegramApi open(String token) {
            return new TelegramApi(URI.create("https://api.telegram.org"), token);
        }
    }

    private final long botId;

    TelegramApi(URI host, String token) {
        if (token == null || !token.matches("[1-9][0-9]{4,17}:[A-Za-z0-9_-]{1,200}")) {
            throw new IllegalArgumentException("Invalid Telegram bot token");
        }
        botId = Long.parseLong(token.substring(0, token.indexOf(':')));
        endpoint = host.resolve("/bot" + token + "/");
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    }

    long botId() { return botId; }

    void useCredential(TelegramApi verified) {
        if (botId != verified.botId) throw new IllegalArgumentException("Bot identity mismatch");
        endpoint = verified.endpoint;
    }

    String username() throws InterruptedException {
        var user = call("getMe", Map.of());
        String username = user.path("username").asString("");
        if (!user.path("is_bot").asBoolean(false) || user.path("id").asLong() != botId
                || !username.matches("[A-Za-z0-9_]{1,32}")) {
            throw new Failure(0);
        }
        return username;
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
            if (response.statusCode() == 401 || response.statusCode() == 404) {
                throw new Failure(0, true);
            }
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

        final boolean rejected;

        Failure(int retrySeconds) { this(retrySeconds, false); }

        Failure(int retrySeconds, boolean rejected) {
            super("Telegram Bot API request failed");
            this.retrySeconds = retrySeconds;
            this.rejected = rejected;
        }

        int retrySeconds() {
            return retrySeconds;
        }
    }
}
