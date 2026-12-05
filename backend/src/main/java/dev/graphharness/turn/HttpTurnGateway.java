package dev.graphharness.turn;

import static dev.graphharness.turn.TurnLoop.*;

import java.io.IOException;
import java.net.URI;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Trusted local gateway or loopback end of an owner-established tunnel. */
public final class HttpTurnGateway implements Gateway, AutoCloseable {
    private final JsonMapper json = new JsonMapper();
    private final HttpClient client;
    private final URI endpoint;
    private final String token;

    public HttpTurnGateway(URI base, String token) {
        if (!"http".equals(base.getScheme()) || !"127.0.0.1".equals(base.getHost())
                || base.getPort() < 1 || base.getPort() > 65535 || base.getUserInfo() != null
                || !base.getPath().isEmpty() || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("Expected a loopback gateway address with port");
        }
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Missing gateway token");
        this.token = token;
        endpoint = base.resolve("/api/v1/llm/turns");
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .proxy(new ProxySelector() {
                    public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
                    public void connectFailed(URI uri, SocketAddress address, IOException failure) {}
                }).build();
    }

    @Override public void close() { client.close(); }

    private record Failure(UUID requestId, String code, String message, String dispatch,
                           Telemetry telemetry, Long retryAfterMs) {}

    @Override public Reply complete(Request request) {
        var timeout = Duration.between(Instant.now(),request.deadline());
        if (timeout.isNegative() || timeout.isZero()) throw new GatewayFailure("deadline_exceeded","not_sent",Telemetry.unknown());
        var http = HttpRequest.newBuilder(endpoint).timeout(timeout)
            .header("Content-Type","application/json").header("Authorization","Bearer " + token)
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request))).build();
        try {
            var response = client.send(http, ignored -> HttpResponse.BodySubscribers.limiting(
                    HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8), 4L * 1024 * 1024));
            if (response.statusCode() == 200) return json.readValue(response.body(),Reply.class);
            if (response.statusCode() == 401) throw new GatewayFailure("auth_required","not_sent",Telemetry.unknown());
            Failure error = json.readValue(response.body(), Failure.class);
            if (error == null || error.telemetry() == null || error.code() == null
                    || !(request.requestId().equals(error.requestId()) || error.requestId() == null && "not_sent".equals(error.dispatch()))
                    || error.dispatch() == null || !List.of("not_sent","sent","unknown").contains(error.dispatch())) {
                throw new GatewayFailure("invalid_response","unknown",Telemetry.unknown());
            }
            throw new GatewayFailure(error.code(),error.dispatch(),error.telemetry());
        } catch (IOException | JacksonException invalid) {
            throw new GatewayFailure("outcome_unknown","unknown",Telemetry.unknown());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new GatewayFailure("cancelled","unknown",Telemetry.unknown());
        }
    }
}
