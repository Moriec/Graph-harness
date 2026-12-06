package dev.graphharness;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class LocalApiTokenFilter extends OncePerRequestFilter {
    private static final String CHALLENGE_PATH = "/api/v1/service/challenge";
    private static final String CHALLENGE_HEADER = "X-Harness-Challenge";
    private static final String TURN_PATH = "/api/v1/llm/turns";
    private final byte[] expected;
    private final byte[] inferenceCredential;
    private final SecretKeySpec challengeKey;

    LocalApiTokenFilter(@Value("${harness.api.token}") String token,
                        @Value("${HARNESS_PROVIDER_TURN_TOKEN:}") String providerToken) {
        if (token.equals(providerToken)) throw new IllegalArgumentException("Dedicated provider token required");
        inferenceCredential = providerToken.isBlank() ? null : ("Bearer " + providerToken).getBytes(StandardCharsets.UTF_8);
        if (token.isBlank()) {
            throw new IllegalArgumentException("The local API token must not be blank");
        }
        expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        challengeKey = new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain
    ) throws ServletException, IOException {
        if ("GET".equals(request.getMethod()) && CHALLENGE_PATH.equals(request.getRequestURI())) {
            respondToChallenge(request, response);
            return;
        }
        var path = request.getRequestURI();
        boolean miniAsset = "GET".equals(request.getMethod())
            && ("/miniapp/".equals(path) || "/miniapp/app.js".equals(path) || "/miniapp/style.css".equals(path));
        boolean miniRequest = "POST".equals(request.getMethod())
            && ("/miniapp/overview".equals(path) || "/miniapp/conversation".equals(path) || "/miniapp/message".equals(path));
        if (miniAsset || miniRequest) {
            // The Mini App API authenticates signed Telegram launch data in the controller.
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("Referrer-Policy", "no-referrer");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Content-Security-Policy", "default-src 'none'; script-src 'self' https://telegram.org; "
                + "style-src 'self' 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; "
                + "frame-ancestors https://web.telegram.org https://*.web.telegram.org https://webk.telegram.org https://webz.telegram.org");
            chain.doFilter(request, response);
            return;
        }
        var authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        byte[] required = TURN_PATH.equals(request.getRequestURI()) && "POST".equals(request.getMethod())
                ? inferenceCredential : expected;
        if (authorization == null || required == null
            || !MessageDigest.isEqual(required, authorization.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (required == inferenceCredential) request.setAttribute("graphHarnessProviderTurn", Boolean.TRUE);
        chain.doFilter(request, response);
    }

    private void respondToChallenge(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var nonce = request.getHeader(CHALLENGE_HEADER);
        if (nonce == null || !nonce.matches("[0-9a-f]{64}")) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(challengeKey);
            var proof = mac.doFinal(nonce.getBytes(StandardCharsets.US_ASCII));
            response.setContentType("text/plain");
            response.setContentLength(proof.length * 2);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.getWriter().write(HexFormat.of().formatHex(proof));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not prove service identity", error);
        }
    }
}
