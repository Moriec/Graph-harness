package dev.graphharness.llm;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class ChatGptOAuth {
    private static final URI OPENAI_ISSUER = URI.create("https://auth.openai.com");
    private static final String AUTHORIZE_PATH = "/api/accounts/authorize";
    private static final String TOKEN_PATH = "/api/accounts/oauth/token";
    // OpenAI publishes this endpoint in its .well-known/openid-configuration.
    private static final String REVOKE_PATH = "/api/accounts/oauth/revoke";
    private static final String CALLBACK_PATH = "/auth/callback";
    private static final String DYNAMIC_CLIENT_ID = "dynamic_agent_client";
    private static final String RESOURCE = "https://api.openai.com/v1";
    private static final String PLAN_SCOPE = "chatgpt.tokens.use.direct";
    private static final String REQUESTED_SCOPES = "openid profile email offline_access resource.invoke " + PLAN_SCOPE;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration REVOKE_TIMEOUT = Duration.ofSeconds(4);
    private static final Set<String> TERMINAL_REFRESH_ERRORS = Set.of(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused"
    );
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9_-]{4,150}");
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final HttpClient client;
    private final URI issuer;
    private final Clock clock;
    private final Duration callbackTimeout;

    ChatGptOAuth() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
            OPENAI_ISSUER, Clock.systemUTC(), Duration.ofMinutes(5));
    }

    ChatGptOAuth(HttpClient client, URI issuer, Clock clock, Duration callbackTimeout) {
        this.client = client;
        this.issuer = issuer;
        this.clock = clock;
        this.callbackTimeout = callbackTimeout;
    }

    Attempt begin(String hostId, String registeredClientId, String registeredSubject, String idTokenHint,
                  boolean requestConsent) {
        if (!hasText(hostId) || (registeredClientId != null
                && (!isIssuedClient(registeredClientId) || !hasText(registeredSubject)))) {
            throw new OAuthException("The saved ChatGPT sign-in registration is incomplete.");
        }
        String verifier = randomValue();
        String nonce = randomValue();
        String state = randomValue();
        String challenge = pkceChallenge(verifier);

        HttpServer listener;
        try {
            listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new OAuthException("The local ChatGPT sign-in listener could not start.");
        }
        String redirect = "http://127.0.0.1:" + listener.getAddress().getPort() + CALLBACK_PATH;
        var params = new HashMap<>(Map.of(
            "client_id", registeredClientId == null ? DYNAMIC_CLIENT_ID : registeredClientId,
            "ext_agent_host_id", hostId, "response_type", "code", "redirect_uri", redirect,
            "scope", REQUESTED_SCOPES, "resource", RESOURCE, "state", state, "nonce", nonce,
            "code_challenge_method", "S256", "code_challenge", challenge
        ));
        if (registeredClientId == null) {
            params.put("agent_name_hint", "Graph Harness");
        } else {
            if (hasText(idTokenHint)) {
                params.put("id_token_hint", idTokenHint);
            }
            if (requestConsent) {
                params.put("prompt", "consent");
            }
        }
        var attempt = new Attempt(listener, URI.create(issuer.resolve(AUTHORIZE_PATH) + "?" + form(params)));
        var callback = new CompletableFuture<AuthorizationCode>();
        attempt.result.whenComplete((session, error) -> callback.cancel(false));
        listener.createContext(CALLBACK_PATH, exchange -> handleCallback(exchange, callback, state, registeredClientId));
        listener.start();
        Thread.startVirtualThread(() -> finishSignIn(attempt, callback, verifier, redirect, nonce, registeredSubject));
        return attempt;
    }

    Session refresh(Session current) {
        if (!hasText(current.refreshToken())) {
            throw new OAuthException("The ChatGPT session needs to be connected again.", true, false);
        }
        var startedAt = clock.instant();
        var tokens = requestTokens(Map.of(
            "grant_type", "refresh_token", "client_id", current.clientId(),
            "refresh_token", current.refreshToken(), "resource", RESOURCE
        ), true);
        String replacement = tokens.path("refresh_token").stringValue("");
        String refreshToken = hasText(replacement) ? replacement : current.refreshToken();
        try {
            // Keep the ID token validated during interactive sign-in as the optional account hint.
            return planSession(tokens, current.clientId(), current.subject(),
                refreshToken, current.idToken(), startedAt, true);
        } catch (OAuthException ex) {
            discardSession(current.clientId(), refreshToken);
            throw ex;
        }
    }

    void revoke(Session current) {
        revoke(current.clientId(), current.refreshToken());
    }

    private void revoke(String clientId, String refreshToken) {
        if (!hasText(refreshToken)) {
            return;
        }
        var request = post(REVOKE_PATH, REVOKE_TIMEOUT, Map.of(
            "client_id", clientId, "token", refreshToken, "token_type_hint", "refresh_token"
        ));
        try {
            revokeOnce(request);
        } catch (OAuthException ex) {
            if (!ex.retryable || Thread.currentThread().isInterrupted()) {
                throw ex;
            }
            try {
                Thread.sleep(Duration.ofMillis(250));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new OAuthException("ChatGPT session revocation was interrupted.");
            }
            revokeOnce(request);
        }
    }

    private void revokeOnce(HttpRequest request) {
        int status = send(request, "ChatGPT session revocation").statusCode();
        if (status != 200) {
            throw new OAuthException("ChatGPT session revocation failed (HTTP " + status + ").", false, status >= 500);
        }
    }

    private void finishSignIn(Attempt attempt, CompletableFuture<AuthorizationCode> callback, String verifier,
                              String redirect, String nonce, String registeredSubject) {
        try {
            AuthorizationCode code;
            try {
                code = callback.get(callbackTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                attempt.stopListener();
            }
            if (attempt.result.isDone()) {
                return;
            }
            var session = exchangeCode(code, verifier, redirect, nonce, registeredSubject);
            if (!attempt.result.complete(session)) {
                discardSession(session.clientId(), session.refreshToken());
            }
        } catch (TimeoutException ex) {
            attempt.result.completeExceptionally(new OAuthException("ChatGPT sign-in timed out."));
        } catch (ExecutionException ex) {
            attempt.result.completeExceptionally(ex.getCause());
        } catch (CancellationException ex) {
            attempt.result.cancel(false);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            attempt.result.completeExceptionally(new OAuthException("ChatGPT sign-in was interrupted."));
        } catch (OAuthException ex) {
            attempt.result.completeExceptionally(ex);
        } catch (RuntimeException ex) {
            attempt.result.completeExceptionally(new OAuthException("ChatGPT sign-in could not finish."));
        }
    }

    private Session exchangeCode(AuthorizationCode code, String verifier, String redirect, String nonce,
                                 String registeredSubject) {
        var startedAt = clock.instant();
        var tokens = requestTokens(Map.of(
            "grant_type", "authorization_code", "client_id", code.clientId, "code", code.value,
            "code_verifier", verifier, "redirect_uri", redirect, "resource", RESOURCE
        ), false);
        String refreshToken = tokens.path("refresh_token").stringValue("");
        try {
            String idToken = tokens.path("id_token").stringValue("");
            String subject = verifyIdentity(idToken, code.clientId, nonce);
            if (registeredSubject != null && !registeredSubject.equals(subject)) {
                throw new OAuthException("The authorized ChatGPT account does not match the saved registration.");
            }
            if (!hasPlanScope(tokens.path("scope"))) {
                discardSession(code.clientId, refreshToken);
                return new Session(code.clientId, subject, null, null, null, Instant.EPOCH, true);
            }
            return planSession(tokens, code.clientId, subject, refreshToken, idToken, startedAt, false);
        } catch (OAuthException ex) {
            discardSession(code.clientId, refreshToken);
            throw ex;
        }
    }

    private void discardSession(String clientId, String refreshToken) {
        try {
            revoke(clientId, refreshToken);
        } catch (OAuthException ignored) {
            // The session was rejected or cancelled. Never use its credentials after this point.
        }
    }

    private Session planSession(JsonNode tokens, String clientId, String subject, String refreshToken, String idToken,
                                Instant startedAt, boolean refreshing) {
        JsonNode scope = tokens.path("scope");
        if (!(refreshing && scope.isMissingNode()) && !hasPlanScope(scope)) {
            throw new OAuthException("The ChatGPT account did not grant permission to use its plan.", refreshing, false);
        }
        String access = tokens.path("access_token").stringValue("");
        var lifetime = tokens.path("expires_in");
        if (!hasText(access) || !access.chars().allMatch(ch -> ch > 32 && ch < 127)
                || !hasText(refreshToken) || !"Bearer".equalsIgnoreCase(tokens.path("token_type").stringValue(""))
                || !lifetime.isIntegralNumber() || !lifetime.canConvertToLong() || lifetime.asLong() <= 0) {
            throw new OAuthException("OpenAI returned an incomplete ChatGPT token response.", refreshing, false);
        }
        try {
            return new Session(clientId, subject, access, refreshToken, idToken,
                startedAt.plusSeconds(lifetime.asLong()), false);
        } catch (DateTimeException | ArithmeticException ex) {
            throw new OAuthException("OpenAI returned an invalid ChatGPT token lifetime.", refreshing, false);
        }
    }

    private static boolean hasPlanScope(JsonNode scope) {
        return Arrays.asList(scope.stringValue("").split("\\s+")).contains(PLAN_SCOPE);
    }

    private JsonNode requestTokens(Map<String, String> fields, boolean refreshing) {
        String operation = refreshing ? "ChatGPT session renewal" : "ChatGPT authorization exchange";
        var response = send(post(TOKEN_PATH, REQUEST_TIMEOUT, fields), operation);
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return readJson(response.body(), "OpenAI returned an invalid ChatGPT token response.");
        }
        if (status >= 400 && status < 500 && refreshing && TERMINAL_REFRESH_ERRORS.contains(errorCode(response.body()))) {
            throw new OAuthException("The ChatGPT session expired or was disconnected. Connect ChatGPT again.", true, false);
        }
        throw new OAuthException(operation + " failed (HTTP " + status + ").");
    }

    private String verifyIdentity(String token, String clientId, String nonce) {
        String invalid = "OpenAI returned an invalid ChatGPT ID token.";
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new OAuthException(invalid);
        }
        try {
            var header = JSON.readTree(DECODER.decode(parts[0]));
            String keyId = header.path("kid").stringValue("");
            if (!"RS256".equals(header.path("alg").stringValue("")) || keyId.isBlank()) {
                throw new OAuthException(invalid);
            }
            var request = HttpRequest.newBuilder(issuer.resolve("/.well-known/jwks.json"))
                .timeout(REQUEST_TIMEOUT).GET().build();
            var response = send(request, "OpenAI signing keys");
            if (response.statusCode() != 200) {
                throw new OAuthException("The OpenAI signing keys could not be loaded.");
            }
            var keys = readJson(response.body(), "OpenAI returned invalid signing keys.").path("keys");
            for (JsonNode key : keys) {
                if (keyId.equals(key.path("kid").stringValue("")) && "RSA".equals(key.path("kty").stringValue(""))
                        && "RS256".equals(key.path("alg").stringValue("RS256"))
                        && "sig".equals(key.path("use").stringValue("sig"))) {
                    var keySpec = new RSAPublicKeySpec(number(key.path("n")), number(key.path("e")));
                    var verifier = Signature.getInstance("SHA256withRSA");
                    verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(keySpec));
                    verifier.update((parts[0] + "." + parts[1]).getBytes(US_ASCII));
                    if (!verifier.verify(DECODER.decode(parts[2]))) {
                        throw new OAuthException(invalid);
                    }
                    return verifyClaims(JSON.readTree(DECODER.decode(parts[1])), clientId, nonce);
                }
            }
            throw new OAuthException("The OpenAI signing key for this ChatGPT ID token was not found.");
        } catch (GeneralSecurityException | IllegalArgumentException | JacksonException ex) {
            throw new OAuthException(invalid);
        }
    }

    private String verifyClaims(JsonNode claims, String clientId, String nonce) {
        JsonNode audience = claims.path("aud");
        boolean matchesAudience = audience.isArray()
            ? audience.size() == 1 && clientId.equals(audience.path(0).stringValue(""))
            : clientId.equals(audience.stringValue(""));
        JsonNode authorizedParty = claims.path("azp");
        JsonNode expiration = claims.path("exp");
        String subject = claims.path("sub").stringValue("");
        if (!matchesAudience || (!authorizedParty.isMissingNode() && !clientId.equals(authorizedParty.stringValue("")))
                || !issuer.toString().equals(claims.path("iss").stringValue("")) || subject.isBlank()
                || !nonce.equals(claims.path("nonce").stringValue("")) || !expiration.isIntegralNumber()
                || !expiration.canConvertToLong() || expiration.asLong() <= clock.instant().getEpochSecond()) {
            throw new OAuthException("The ChatGPT ID token does not match this sign-in.");
        }
        return subject;
    }

    private void handleCallback(HttpExchange exchange, CompletableFuture<AuthorizationCode> callback, String state,
                                String registeredClientId) throws IOException {
        AuthorizationCode result = null;
        OAuthException failure = null;
        try (exchange) {
            var uri = exchange.getRequestURI();
            if (!"GET".equals(exchange.getRequestMethod()) || !CALLBACK_PATH.equals(uri.getRawPath())
                    || callback.isDone()) {
                reply(exchange, 400, "Invalid callback.");
                return;
            }
            var query = parseCallback(uri.getRawQuery());
            if (!state.equals(query.get("state"))) {
                reply(exchange, 400, "The request did not match the active sign-in.");
                return;
            }
            if (query.containsKey("error")) {
                failure = new OAuthException("ChatGPT sign-in was cancelled or denied.");
            } else {
                String clientId = query.getOrDefault("client_id", registeredClientId);
                String code = query.get("code");
                if (isIssuedClient(clientId) && hasText(code)
                        && (registeredClientId == null || registeredClientId.equals(clientId))
                        && issuer.toString().equals(query.getOrDefault("iss", issuer.toString()))) {
                    result = new AuthorizationCode(code, clientId);
                } else {
                    failure = new OAuthException("The ChatGPT authorization callback is invalid.");
                }
            }
            if (failure == null) {
                reply(exchange, 200, "Authorization returned to Graph Harness. You can close this tab.");
            } else {
                reply(exchange, 400, "ChatGPT sign-in did not complete. Return to Graph Harness.");
            }
        } finally {
            // Finish the HTTP exchange before the waiting worker stops the listener.
            if (failure != null) {
                callback.completeExceptionally(failure);
            } else if (result != null) {
                callback.complete(result);
            }
        }
    }

    private static Map<String, String> parseCallback(String query) {
        if (query == null) {
            return Map.of();
        }
        var values = new HashMap<String, String>();
        try {
            for (String entry : query.split("&", -1)) {
                String[] pair = entry.split("=", 2);
                if (pair.length != 2 || values.putIfAbsent(URLDecoder.decode(pair[0], UTF_8),
                        URLDecoder.decode(pair[1], UTF_8)) != null) {
                    return Map.of();
                }
            }
        } catch (IllegalArgumentException ex) {
            return Map.of();
        }
        return values;
    }

    private static void reply(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = message.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private HttpRequest post(String path, Duration timeout, Map<String, String> fields) {
        return HttpRequest.newBuilder(issuer.resolve(path)).timeout(timeout)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build();
    }

    private HttpResponse<String> send(HttpRequest request, String operation) {
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString(UTF_8));
        try {
            return pending.get(request.timeout().orElse(REQUEST_TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new OAuthException(operation + " was interrupted.");
        } catch (TimeoutException ex) {
            pending.cancel(true);
            throw new OAuthException(operation + " timed out.", false, true);
        } catch (ExecutionException | CancellationException ex) {
            throw new OAuthException(operation + " could not reach OpenAI.", false, true);
        }
    }

    private static JsonNode readJson(String body, String failure) {
        try {
            var parsed = JSON.readTree(body);
            if (parsed != null && parsed.isObject()) {
                return parsed;
            }
        } catch (JacksonException ignored) {
            // The response can contain credentials. Use the fixed diagnostic below.
        }
        throw new OAuthException(failure);
    }

    private static String errorCode(String body) {
        try {
            JsonNode bodyNode = JSON.readTree(body);
            if (bodyNode == null) {
                return "";
            }
            JsonNode error = bodyNode.path("error");
            return error.path("code").stringValue(error.stringValue(""));
        } catch (JacksonException ex) {
            return "";
        }
    }

    private static BigInteger number(JsonNode value) {
        return new BigInteger(1, DECODER.decode(value.stringValue("")));
    }

    private static String randomValue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64URL.encodeToString(bytes);
    }

    private static String pkceChallenge(String verifier) {
        try {
            return BASE64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("The Java runtime is missing SHA-256.", ex);
        }
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
            .map(entry -> URLEncoder.encode(entry.getKey(), UTF_8) + "=" + URLEncoder.encode(entry.getValue(), UTF_8))
            .collect(Collectors.joining("&"));
    }

    private static boolean isIssuedClient(String clientId) {
        return clientId != null && CLIENT_ID.matcher(clientId).matches() && !DYNAMIC_CLIENT_ID.equals(clientId);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    static final class Attempt implements AutoCloseable {
        private HttpServer listener;
        private final URI authorizationUrl;
        private final CompletableFuture<Session> result = new CompletableFuture<>();

        private Attempt(HttpServer listener, URI authorizationUrl) {
            this.listener = listener;
            this.authorizationUrl = authorizationUrl;
        }

        URI authorizationUrl() {
            return authorizationUrl;
        }

        CompletableFuture<Session> result() {
            return result;
        }

        @Override
        public void close() {
            result.cancel(false);
            stopListener();
        }

        private synchronized void stopListener() {
            if (listener != null) {
                listener.stop(0);
                listener = null;
            }
        }
    }

    record Session(String clientId, String subject, String accessToken, String refreshToken, String idToken,
                   Instant expiresAt, boolean consentRequired) {
        @Override
        public String toString() {
            return "ChatGPT OAuth session";
        }
    }

    private record AuthorizationCode(String value, String clientId) {
        @Override
        public String toString() {
            return "ChatGPT authorization code";
        }
    }

    static final class OAuthException extends RuntimeException {
        private final boolean needsReconnect;
        private final boolean retryable;

        OAuthException(String message) {
            this(message, false, false);
        }

        private OAuthException(String message, boolean needsReconnect, boolean retryable) {
            super(message);
            this.needsReconnect = needsReconnect;
            this.retryable = retryable;
        }

        boolean needsReconnect() {
            return needsReconnect;
        }
    }
}
