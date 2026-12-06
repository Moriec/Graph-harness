package dev.graphharness.kernel;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class TelegramMiniAppAuth {
    private static final JsonMapper JSON = new JsonMapper();
    private final TelegramTokenCipher cipher;
    private final Path tokenFile;

    TelegramMiniAppAuth(TelegramTokenCipher cipher, @Value("${HARNESS_TELEGRAM_TOKEN_FILE:}") String tokenFile) {
        this.cipher = cipher;
        this.tokenFile = tokenFile.isBlank() ? null : Path.of(tokenFile);
    }

    private record Binding(long bot, byte[] sealedToken, long user, long boundAt) {}

    void requireOwner(Connection db, String data) throws SQLException {
        if (data == null || data.isBlank() || data.length() > 16_384 || !KernelRouting.hasTable(db, "telegram_bot")) {
            throw denied();
        }
        // Authenticate against the same SQLite snapshot used to select the task and its transcript.
        String since = KernelDatabase.hasColumn(db, "telegram_owner", "bound_at") ? "o.bound_at" : "NULL";
        var binding = KernelDatabase.one(db, "SELECT b.id,b.sealed_token,o.user_id," + since
            + " FROM telegram_bot b JOIN telegram_owner o ON b.slot=o.slot WHERE b.slot=1 AND o.chat_id IS NOT NULL AND o.user_id IS NOT NULL",
            row -> new Binding(row.getLong(1), row.getBytes(2), row.getLong(3), row.getLong(4)));
        if (binding == null) throw denied();
        try {
            var fields = new TreeMap<String,String>();
            for (var pair : data.split("&", -1)) {
                int sep = pair.indexOf('=');
                if (sep <= 0) throw denied();
                String key = URLDecoder.decode(pair.substring(0, sep), UTF_8);
                String value = URLDecoder.decode(pair.substring(sep + 1), UTF_8);
                if (!key.matches("[a-zA-Z0-9_]{1,64}") || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                    || fields.putIfAbsent(key, value) != null) throw denied();
            }
            String hash = fields.remove("hash");
            if (hash == null || !hash.matches("[0-9a-f]{64}")) throw denied();
            long issued = Long.parseLong(fields.getOrDefault("auth_date", ""));
            long now = Instant.now().getEpochSecond();
            if (issued < now - 3600 || issued > now + 30 || (binding.boundAt() > 0 && issued <= binding.boundAt() / 1000)) {
                throw denied();
            }
            String check = fields.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("\n"));
            String token = token(binding);
            if (!token.startsWith(binding.bot() + ":")) throw denied();
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("WebAppData".getBytes(UTF_8), "HmacSHA256"));
            byte[] secret = mac.doFinal(token.getBytes(UTF_8));
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(hash), mac.doFinal(check.getBytes(UTF_8)))) throw denied();
            var user = JSON.readTree(fields.getOrDefault("user", "{}")).path("id");
            if (!user.isIntegralNumber() || !user.canConvertToLong() || user.longValue() != binding.user()) throw denied();
        } catch (IllegalArgumentException | JacksonException malformed) {
            throw denied();
        } catch (GeneralSecurityException | IOException unavailable) {
            throw new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "telegram_unavailable", "Служба Telegram временно недоступна.");
        }
    }

    private String token(Binding binding) throws IOException, GeneralSecurityException {
        if (tokenFile == null) {
            if (binding.sealedToken() == null) throw denied();
            return cipher.openTelegramToken(binding.sealedToken());
        }
        try (var stream = Files.newInputStream(tokenFile)) {
            byte[] bytes = stream.readNBytes(1025);
            if (bytes.length > 1024) throw denied();
            return new String(bytes, UTF_8).strip();
        }
    }

    private static KernelProblem denied() {
        return new KernelProblem(HttpStatus.UNAUTHORIZED, "telegram_auth_required", "Откройте приложение из меню привязанного бота.");
    }
}
