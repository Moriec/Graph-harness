package dev.graphharness.kernel;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
final class GoogleCalendarHttp {
    private static final JsonMapper JSON = new JsonMapper();
    private final String credentialsFile;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private Access access;

    GoogleCalendarHttp(@Value("${HARNESS_GOOGLE_CALENDAR_CREDENTIALS_FILE:}") String credentialsFile) {
        this.credentialsFile = credentialsFile;
    }

    OwnerCalendar.Response request(String method, String path, JsonNode body) {
        var request = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/calendar/v3" + path))
            .timeout(Duration.ofSeconds(12)).header("Authorization", "Bearer " + token())
            .header("Content-Type", "application/json").method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response = send(request.build());
        if (response.statusCode() == 401) {
            synchronized (this) {
                access = null;
            }
        }
        return new OwnerCalendar.Response(response.statusCode(), parse(response.body()));
    }

    private synchronized String token() {
        if (access != null && access.expiresAt().isAfter(Instant.now().plusSeconds(30))) {
            return access.token();
        }
        if (credentialsFile.isBlank()) {
            throw OwnerCalendar.unavailable();
        }
        JsonNode credentials;
        try {
            credentials = parse(Files.readString(Path.of(credentialsFile)));
        } catch (IOException | IllegalArgumentException error) {
            throw OwnerCalendar.unavailable();
        }
        String clientId = value(credentials, "client_id");
        String clientSecret = value(credentials, "client_secret");
        String refreshToken = value(credentials, "refresh_token");
        String form = "grant_type=refresh_token&client_id=" + OwnerCalendar.encode(clientId)
            + "&client_secret=" + OwnerCalendar.encode(clientSecret) + "&refresh_token=" + OwnerCalendar.encode(refreshToken);
        var request = HttpRequest.newBuilder(URI.create("https://oauth2.googleapis.com/token"))
            .timeout(Duration.ofSeconds(12)).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        var result = send(request);
        if (result.statusCode() != 200) {
            throw OwnerCalendar.unavailable();
        }
        var body = parse(result.body());
        access = new Access(value(body, "access_token"), Instant.now().plusSeconds(body.path("expires_in").asLong(300)));
        return access.token();
    }

    private static String value(JsonNode json, String key) {
        String value = json.path(key).asString("");
        if (value.isBlank()) {
            throw OwnerCalendar.unavailable();
        }
        return value;
    }

    private static JsonNode parse(String body) {
        try {
            return JSON.readTree(body);
        } catch (JacksonException invalid) {
            throw OwnerCalendar.unavailable();
        }
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException failure) {
            throw OwnerCalendar.unavailable();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw OwnerCalendar.unavailable();
        }
    }

    @PreDestroy
    void close() {
        http.shutdownNow();
    }

    private record Access(String token, Instant expiresAt) {}
}
