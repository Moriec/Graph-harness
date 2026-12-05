package dev.graphharness.llm;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class ChatGptOAuthTest {
    private static final String CLIENT_ID = "oaiapp_registered";
    private static final String SUBJECT = "opaque-account-subject";
    private static final String RESOURCE = "https://api.openai.com/v1";
    private static final String PLAN_SCOPE = "chatgpt.tokens.use.direct";
    private static final Instant NOW = Instant.parse("2026-12-05T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final KeyPair KEY_PAIR = generateKey();

    private final AtomicInteger exchanges = new AtomicInteger();
    private final CompletableFuture<Map<String, String>> tokenForm = new CompletableFuture<>();
    private final CompletableFuture<Map<String, String>> revokeForm = new CompletableFuture<>();
    private final AtomicInteger revocations = new AtomicInteger();
    private volatile CompletableFuture<Void> releaseTokenResponse = CompletableFuture.completedFuture(null);
    private volatile String tokenBody = "";
    private volatile int tokenStatus = 200;
    private volatile int firstRevocationStatus = 200;
    private HttpServer provider;
    private HttpClient client;
    private URI issuer;
    private ChatGptOAuth oauth;

    @BeforeEach
    void startProvider() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/api/accounts/oauth/token", exchange -> {
            exchanges.incrementAndGet();
            tokenForm.complete(readForm(exchange));
            releaseTokenResponse.orTimeout(5, TimeUnit.SECONDS).join();
            respond(exchange, tokenStatus, tokenBody);
        });
        provider.createContext("/api/accounts/oauth/revoke", exchange -> {
            revokeForm.complete(readForm(exchange));
            int status = revocations.getAndIncrement() == 0 ? firstRevocationStatus : 200;
            respond(exchange, status, "");
        });
        provider.createContext("/.well-known/jwks.json", exchange -> {
            var key = (RSAPublicKey) KEY_PAIR.getPublic();
            String jwks = JSON.writeValueAsString(Map.of("keys", new Object[]{Map.of(
                "kid", "test-key", "kty", "RSA", "n", BASE64.encodeToString(key.getModulus().toByteArray()),
                "e", BASE64.encodeToString(key.getPublicExponent().toByteArray())
            )}));
            respond(exchange, 200, jwks);
        });
        provider.start();
        issuer = URI.create("http://127.0.0.1:" + provider.getAddress().getPort());
        client = HttpClient.newHttpClient();
        oauth = new ChatGptOAuth(client, issuer, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(15));
    }

    @AfterEach
    void stopProvider() {
        provider.stop(0);
        client.close();
    }

    @Test
    void exchangesOnlyTheMatchingCallbackAndAcceptsSingleAudienceArrayWithoutAzp() throws Exception {
        try (var attempt = oauth.begin("stable-host", null, null, null, false)) {
            var url = attempt.authorizationUrl();
            var authorization = form(url.getRawQuery());
            var redirect = URI.create(authorization.get("redirect_uri"));
            assertThat(url.getPath()).isEqualTo("/api/accounts/authorize");
            assertThat(authorization)
                .containsEntry("client_id", "dynamic_agent_client")
                .containsEntry("agent_name_hint", "Graph Harness")
                .containsEntry("ext_agent_host_id", "stable-host")
                .containsEntry("resource", RESOURCE)
                .containsEntry("response_type", "code")
                .containsEntry("code_challenge_method", "S256")
                .doesNotContainKey("id_token_hint");
            assertThat(authorization.get("scope").split(" ")).containsExactlyInAnyOrder(
                "openid", "profile", "email", "offline_access", "resource.invoke", PLAN_SCOPE);
            assertThat(redirect.getHost()).isEqualTo("127.0.0.1");
            assertThat(redirect.getPath()).isEqualTo("/auth/callback");
            assertThat(redirect.getPort()).isPositive();
            assertThat(authorization.get("state")).isNotEqualTo(authorization.get("nonce"));
            String idToken = signedIdToken(new String[]{CLIENT_ID}, SUBJECT, authorization.get("nonce"));
            tokenBody = tokens(idToken, "refresh-from-code", PLAN_SCOPE);

            assertThat(callback(redirect, "state=unrelated&code=ignored&client_id=" + CLIENT_ID)).isEqualTo(400);
            assertThat(callback(redirect, "state=wrong&state=" + authorization.get("state")
                + "&code=ignored&client_id=" + CLIENT_ID)).isEqualTo(400);
            assertThat(attempt.result()).isNotCompleted();
            assertThat(callback(redirect, "state=" + authorization.get("state")
                + "&code=valid%2Bcode&client_id=" + CLIENT_ID)).isEqualTo(200);

            var session = attempt.result().get(5, TimeUnit.SECONDS);
            assertThat(session).isEqualTo(new ChatGptOAuth.Session(
                CLIENT_ID, SUBJECT, "access-from-provider", "refresh-from-code", idToken, NOW.plusSeconds(3600), false));
            assertThat(session.toString()).doesNotContain(session.accessToken(), session.refreshToken(), idToken);
            var submitted = tokenForm.get(5, TimeUnit.SECONDS);
            assertThat(submitted).containsEntry("grant_type", "authorization_code").containsEntry("code", "valid+code")
                .containsEntry("client_id", CLIENT_ID).containsEntry("redirect_uri", redirect.toString())
                .containsEntry("resource", RESOURCE).doesNotContainKey("client_secret");
            assertThat(BASE64.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(submitted.get("code_verifier").getBytes(UTF_8))))
                .isEqualTo(authorization.get("code_challenge"));
            assertThat(exchanges.get()).isEqualTo(1);
        }
    }

    @Test
    void returningLoginUsesSavedClientAndAcceptsAnOmittedCallbackClientId() throws Exception {
        try (var attempt = oauth.begin("stable-host", CLIENT_ID, SUBJECT, "retained-id-token", false)) {
            var authorization = form(attempt.authorizationUrl().getRawQuery());
            assertThat(authorization).containsEntry("client_id", CLIENT_ID)
                .containsEntry("ext_agent_host_id", "stable-host")
                .containsEntry("id_token_hint", "retained-id-token").doesNotContainKey("agent_name_hint");
            tokenBody = tokens(signedIdToken(CLIENT_ID, SUBJECT, authorization.get("nonce")), "refresh", PLAN_SCOPE);

            assertThat(callback(URI.create(authorization.get("redirect_uri")),
                "state=" + authorization.get("state") + "&code=returning-code")).isEqualTo(200);
            assertThat(attempt.result().get(5, TimeUnit.SECONDS).subject()).isEqualTo(SUBJECT);
            assertThat(tokenForm.get(5, TimeUnit.SECONDS)).containsEntry("client_id", CLIENT_ID);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"different-subject", "wrong-nonce", "wrong-audience", "invalid-signature"})
    void rejectsAndRevokesUnusableInitialCredentials(String failure) throws Exception {
        try (var attempt = oauth.begin("stable-host", CLIENT_ID, SUBJECT, null, false)) {
            var authorization = form(attempt.authorizationUrl().getRawQuery());
            String subject = failure.equals("different-subject") ? "different-subject" : SUBJECT;
            String nonce = failure.equals("wrong-nonce") ? "other-nonce" : authorization.get("nonce");
            String audience = failure.equals("wrong-audience") ? "other-client" : CLIENT_ID;
            String idToken = signedIdToken(audience, subject, nonce);
            if (failure.equals("invalid-signature")) {
                String[] segments = idToken.split("\\.");
                idToken = segments[0] + "." + segments[1] + "." + BASE64.encodeToString(new byte[256]);
            }
            tokenBody = tokens(idToken, "unused-refresh", PLAN_SCOPE);

            assertThat(callback(URI.create(authorization.get("redirect_uri")),
                "state=" + authorization.get("state") + "&code=returning-code")).isEqualTo(200);
            assertThatThrownBy(() -> attempt.result().get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(ChatGptOAuth.OAuthException.class)
                .hasMessageNotContaining("unused-refresh");
            assertThat(revokeForm.get(5, TimeUnit.SECONDS)).containsEntry("client_id", CLIENT_ID)
                .containsEntry("token", "unused-refresh").containsEntry("token_type_hint", "refresh_token");
        }
    }

    @Test
    void retainsVerifiedRegistrationWhenThePlanGrantIsDeclined() throws Exception {
        try (var attempt = oauth.begin("stable-host", null, null, null, false)) {
            var authorization = form(attempt.authorizationUrl().getRawQuery());
            tokenBody = tokens(signedIdToken(CLIENT_ID, SUBJECT, authorization.get("nonce")), "unused-refresh", "openid");
            assertThat(callback(URI.create(authorization.get("redirect_uri")),
                "state=" + authorization.get("state") + "&code=valid-code&client_id=" + CLIENT_ID)).isEqualTo(200);

            var session = attempt.result().get(5, TimeUnit.SECONDS);
            assertThat(session.clientId()).isEqualTo(CLIENT_ID);
            assertThat(session.subject()).isEqualTo(SUBJECT);
            assertThat(session.accessToken()).isNull();
            assertThat(session.refreshToken()).isNull();
            assertThat(session.consentRequired()).isTrue();
            assertThat(revokeForm.get(5, TimeUnit.SECONDS)).containsEntry("token", "unused-refresh");
        }
    }

    @Test
    void requestsConsentOnlyWhenReenablingPlanUseForAnExistingRegistration() {
        try (var attempt = oauth.begin("stable-host", CLIENT_ID, SUBJECT, null, true)) {
            assertThat(form(attempt.authorizationUrl().getRawQuery()))
                .containsEntry("client_id", CLIENT_ID).containsEntry("prompt", "consent");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"error=access_denied&code=forbidden", "code=forbidden&client_id=oaiapp_other"})
    void stopsOnMatchingDeniedOrDifferentRegistrationCallback(String response) throws Exception {
        try (var attempt = oauth.begin("stable-host", CLIENT_ID, SUBJECT, null, false)) {
            var authorization = form(attempt.authorizationUrl().getRawQuery());
            assertThat(callback(URI.create(authorization.get("redirect_uri")),
                "state=" + authorization.get("state") + "&" + response)).isEqualTo(400);
            assertThatThrownBy(() -> attempt.result().get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(ChatGptOAuth.OAuthException.class);
            assertThat(exchanges.get()).isZero();
        }
    }

    @Test
    void closeCancelsAndReleasesTheListener() {
        var attempt = oauth.begin("stable-host", null, null, null, false);
        var authorization = form(attempt.authorizationUrl().getRawQuery());
        var redirect = URI.create(authorization.get("redirect_uri"));
        attempt.close();
        attempt.close();

        assertThatThrownBy(attempt.result()::join).isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> callback(redirect, "state=" + authorization.get("state")
            + "&code=timed-out")).isInstanceOf(IOException.class);
        assertThat(exchanges.get()).isZero();
    }

    @Test
    void timeoutCompletesTheAttemptAndReleasesTheListener() {
        var fastTimeout = new ChatGptOAuth(client, issuer, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMillis(20));
        try (var attempt = fastTimeout.begin("stable-host", null, null, null, false)) {
            var redirect = URI.create(form(attempt.authorizationUrl().getRawQuery()).get("redirect_uri"));
            assertThatThrownBy(() -> attempt.result().get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(ChatGptOAuth.OAuthException.class);
            assertThatThrownBy(() -> callback(redirect, "state=late")).isInstanceOf(IOException.class);
            assertThat(exchanges.get()).isZero();
        }
    }

    @Test
    void revokesCredentialsIssuedAfterCancellingDuringTheExchange() throws Exception {
        try (var attempt = oauth.begin("stable-host", null, null, null, false)) {
            var authorization = form(attempt.authorizationUrl().getRawQuery());
            var redirect = URI.create(authorization.get("redirect_uri"));
            tokenBody = tokens(signedIdToken(CLIENT_ID, SUBJECT, authorization.get("nonce")), "late-refresh", PLAN_SCOPE);
            releaseTokenResponse = new CompletableFuture<>();
            try {
                assertThat(callback(redirect, "state=" + authorization.get("state")
                    + "&code=valid-code&client_id=" + CLIENT_ID)).isEqualTo(200);
                assertThat(tokenForm.get(5, TimeUnit.SECONDS)).containsEntry("code", "valid-code");
                attempt.close();
                assertThatThrownBy(attempt.result()::join).isInstanceOf(CancellationException.class);
            } finally {
                releaseTokenResponse.complete(null);
            }

            assertThat(revokeForm.get(5, TimeUnit.SECONDS)).containsEntry("client_id", CLIENT_ID)
                .containsEntry("token", "late-refresh");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "rotated-refresh"})
    void usesTheRefreshGrantAndRetainsTheIdTokenWhenOmitted(String replacement) throws Exception {
        tokenBody = tokens("", replacement, "");
        var renewed = oauth.refresh(current());

        assertThat(renewed).isEqualTo(new ChatGptOAuth.Session(CLIENT_ID, SUBJECT, "access-from-provider",
            replacement.isEmpty() ? "old-refresh" : replacement, "old-id", NOW.plusSeconds(3600), false));
        assertThat(tokenForm.get(5, TimeUnit.SECONDS)).containsExactlyInAnyOrderEntriesOf(Map.of(
            "grant_type", "refresh_token", "client_id", CLIENT_ID, "refresh_token", "old-refresh", "resource", RESOURCE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid_grant", "refresh_token_reused", "server_error"})
    void distinguishesTerminalRefreshErrorsWithoutExposingProviderText(String error) {
        tokenStatus = error.equals("server_error") ? 503 : 400;
        tokenBody = JSON.writeValueAsString(Map.of("error", error, "error_description", "provider said old-refresh"));
        assertThatThrownBy(() -> oauth.refresh(current())).isInstanceOfSatisfying(ChatGptOAuth.OAuthException.class,
            ex -> {
                assertThat(ex.needsReconnect()).isEqualTo(!error.equals("server_error"));
                assertThat(ex.getMessage()).doesNotContain("old-refresh");
            });
    }

    @Test
    void discardsRotatedCredentialsWhenRenewalLosesThePlanGrant() throws Exception {
        tokenBody = tokens("", "rotated-refresh", "openid");

        assertThatThrownBy(() -> oauth.refresh(current())).isInstanceOfSatisfying(ChatGptOAuth.OAuthException.class,
            ex -> assertThat(ex.needsReconnect()).isTrue());
        assertThat(revokeForm.get(5, TimeUnit.SECONDS)).containsEntry("token", "rotated-refresh");
    }

    @Test
    void treatsAnUnparseableRefreshResponseAsAnUnconfirmedFailure() {
        tokenBody = "<html>upstream unable to complete</html>";

        assertThatThrownBy(() -> oauth.refresh(current())).isInstanceOfSatisfying(ChatGptOAuth.OAuthException.class,
            ex -> assertThat(ex.needsReconnect()).isFalse());
    }

    @Test
    void revokesTheRenewableCredentialWithTheIssuedClient() throws Exception {
        oauth.revoke(current());

        assertThat(revokeForm.get(5, TimeUnit.SECONDS)).containsExactlyInAnyOrderEntriesOf(Map.of(
            "client_id", CLIENT_ID, "token", "old-refresh", "token_type_hint", "refresh_token"));
    }

    @Test
    void retriesRevocationAfterATemporaryProviderFailure() {
        firstRevocationStatus = 503;

        oauth.revoke(current());

        assertThat(revocations.get()).isEqualTo(2);
    }

    private ChatGptOAuth.Session current() {
        return new ChatGptOAuth.Session(CLIENT_ID, SUBJECT, "old-access", "old-refresh", "old-id", NOW, false);
    }

    private int callback(URI address, String query) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(address + "?" + query))
            .timeout(Duration.ofSeconds(3)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String signedIdToken(Object audience, String subject, String nonce) throws GeneralSecurityException {
        var header = Map.of("alg", "RS256", "kid", "test-key");
        var claims = Map.of("iss", issuer.toString(), "aud", audience, "sub", subject, "nonce", nonce,
            "iat", NOW.minusSeconds(1).getEpochSecond(), "exp", NOW.plusSeconds(3600).getEpochSecond());
        String message = BASE64.encodeToString(JSON.writeValueAsBytes(header)) + "."
            + BASE64.encodeToString(JSON.writeValueAsBytes(claims));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(KEY_PAIR.getPrivate());
        signature.update(message.getBytes(UTF_8));
        return message + "." + BASE64.encodeToString(signature.sign());
    }

    private static String tokens(String idToken, String refreshToken, String scope) {
        var payload = JSON.createObjectNode().put("access_token", "access-from-provider")
            .put("token_type", "Bearer").put("expires_in", 3600);
        if (!idToken.isEmpty()) {
            payload.put("id_token", idToken);
        }
        if (!refreshToken.isEmpty()) {
            payload.put("refresh_token", refreshToken);
        }
        if (!scope.isEmpty()) {
            payload.put("scope", scope);
        }
        return JSON.writeValueAsString(payload);
    }

    private static KeyPair generateKey() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        return form(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
    }

    private static Map<String, String> form(String text) {
        var result = new HashMap<String, String>();
        for (String pair : text.split("&")) {
            String[] parts = pair.split("=", 2);
            result.put(URLDecoder.decode(parts[0], UTF_8), URLDecoder.decode(parts[1], UTF_8));
        }
        return result;
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        try (exchange) {
            byte[] body = text.getBytes(UTF_8);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        }
    }
}
