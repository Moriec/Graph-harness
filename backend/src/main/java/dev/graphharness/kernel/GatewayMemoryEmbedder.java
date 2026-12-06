package dev.graphharness.kernel;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

final class GatewayMemoryEmbedder implements MemoryEmbedder, AutoCloseable {
    private static final JsonMapper JSON = new JsonMapper();
    private final HttpClient client;
    private final URI endpoint;
    private final String token;
    private final String model;
    private final Semaphore slots = new Semaphore(2, true);

    GatewayMemoryEmbedder(String address, String token, String model, String ownerToken) {
        this.token = token;
        this.model = model;
        if (address.isBlank()) {
            endpoint = null;
            client = null;
            return;
        }
        URI base;
        try {
            base = URI.create(address);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Expected a loopback embedding gateway address with port");
        }
        if (!"http".equals(base.getScheme()) || !"127.0.0.1".equals(base.getHost())
            || base.getPort() < 1 || base.getPort() > 65535 || base.getUserInfo() != null
            || !base.getPath().isEmpty() || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("Expected a loopback embedding gateway address with port");
        }
        if (token.isBlank() || !token.chars().allMatch(c -> c >= 33 && c <= 126) || token.equals(ownerToken) || model.isBlank()) {
            throw new IllegalArgumentException("The embedding gateway requires a dedicated credential and a model ID");
        }
        endpoint = base.resolve("/api/v1/embeddings");
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).proxy(new ProxySelector() {
                @Override public List<Proxy> select(URI ignored) { return List.of(Proxy.NO_PROXY); }
                @Override public void connectFailed(URI ignored, SocketAddress proxy, IOException failure) {}
            }).build();
    }

    private record Request(UUID requestId, String model, String purpose, String text, int maxInputTokens) {}
    private record Reply(UUID requestId, String model, float[] embedding) {}

    @Override public String model() {
        return model;
    }

    @Override public float[] embed(String text, boolean query) {
        if (endpoint == null) throw KernelProblem.unavailable("Memory embedding gateway is not configured", null);
        boolean acquired = false;
        try {
            acquired = slots.tryAcquire(4, TimeUnit.SECONDS);
            if (!acquired) throw KernelProblem.unavailable("Memory embedding gateway is busy", null);
            var input = new Request(UUID.randomUUID(), model, query ? "query" : "passage", text, 512);
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(input))).build();
            var response = client.send(request, ignored -> HttpResponse.BodySubscribers.limiting(
                HttpResponse.BodySubscribers.ofByteArray(), 32_768));
            if (response.statusCode() != 200) throw new IOException("Embedding gateway rejected the request");
            var reply = JSON.readValue(response.body(), Reply.class);
            if (reply == null || !input.requestId().equals(reply.requestId()) || !model.equals(reply.model())
                || reply.embedding() == null || reply.embedding().length == 0 || reply.embedding().length > 4096) {
                throw new IOException("Invalid embedding gateway response");
            }
            return reply.embedding();
        } catch (IOException | tools.jackson.core.JacksonException failure) {
            throw KernelProblem.unavailable("Could not read the embedding gateway", null);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw KernelProblem.unavailable("Embedding gateway request interrupted", null);
        } finally {
            if (acquired) slots.release();
        }
    }

    @Override public void close() {
        if (client != null) client.close();
    }
}
