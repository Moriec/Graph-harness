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
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final String calendarBase;
    private final URI tokenEndpoint;
    private final Session external;

    @Autowired
    GoogleCalendarHttp(@Value("${HARNESS_GOOGLE_CALENDAR_CREDENTIALS_FILE:}") String credentialsFile) {
        this(credentialsFile, "https://www.googleapis.com/calendar/v3", URI.create("https://oauth2.googleapis.com/token"));
    }

    GoogleCalendarHttp(String credentialsFile, String calendarBase, URI tokenEndpoint) {
        this.credentialsFile = credentialsFile;
        this.calendarBase = calendarBase;
        this.tokenEndpoint = tokenEndpoint;
        this.external = new Session(this::readExternal);
    }

    boolean externallyManaged() {
        return !credentialsFile.isBlank();
    }

    boolean hasExternalCredentials() {
        try {
            readExternal();
            return true;
        } catch (KernelProblem error) {
            return false;
        }
    }

    private CalendarConnection.Credentials readExternal() {
        if (!externallyManaged()) throw OwnerCalendar.unavailable();
        try {
            var json = parse(Files.readString(Path.of(credentialsFile)));
            return new CalendarConnection.Credentials(value(json, "client_id"), value(json, "client_secret"), value(json, "refresh_token"));
        } catch (IOException | IllegalArgumentException error) {
            throw OwnerCalendar.unavailable();
        }
    }

    OwnerCalendar.Response request(String method, String path, JsonNode body) {
        return external.request(method, path, body);
    }

    OwnerCalendar.Transport session(CalendarConnection.Credentials credentials) {
        return new Session(() -> credentials);
    }

    private final class Session implements OwnerCalendar.Transport {
        private final Supplier<CalendarConnection.Credentials> credentials;
        private Access access;

        Session(Supplier<CalendarConnection.Credentials> credentials) {
            this.credentials = credentials;
        }

        @Override public synchronized OwnerCalendar.Response request(String method, String path, JsonNode body) {
            if (access == null || !access.expiresAt().isAfter(Instant.now().plusSeconds(30))) {
                access = refresh(credentials.get());
            }
            var request = HttpRequest.newBuilder(URI.create(calendarBase + path))
                .timeout(Duration.ofSeconds(12)).header("Authorization", "Bearer " + access.token())
                .header("Content-Type", "application/json").method(method, body == null
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            var response = send(request.build());
            if (response.statusCode() == 401) access = null;
            return new OwnerCalendar.Response(response.statusCode(), parse(response.body()));
        }
    }

    private Access refresh(CalendarConnection.Credentials credentials) {
        String form = "grant_type=refresh_token&client_id=" + OwnerCalendar.encode(credentials.clientId())
            + "&client_secret=" + OwnerCalendar.encode(credentials.clientSecret()) + "&refresh_token=" + OwnerCalendar.encode(credentials.refreshToken());
        var request = HttpRequest.newBuilder(tokenEndpoint)
            .timeout(Duration.ofSeconds(12)).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        var result = send(request);
        if (result.statusCode() != 200) {
            throw OwnerCalendar.unavailable();
        }
        var body = parse(result.body());
        return new Access(value(body, "access_token"), Instant.now().plusSeconds(body.path("expires_in").asLong(300)));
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

    private record Access(String token, Instant expiresAt) {
        @Override public String toString() { return "Google access token"; }
    }
}
