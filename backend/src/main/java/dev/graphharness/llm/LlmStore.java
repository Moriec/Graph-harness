package dev.graphharness.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.graphharness.kernel.CalendarCredentialCipher;
import dev.graphharness.kernel.TelegramTokenCipher;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class LlmStore implements TelegramTokenCipher, CalendarCredentialCipher {
    private static final String TELEGRAM_PURPOSE = "graph-harness/telegram-token/v1";
    private static final String CALENDAR_PURPOSE = "graph-harness/google-calendar/v1";
    private static final byte FIRST_VERSION = 1;
    private static final byte FILE_VERSION = 2;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String STORAGE_MESSAGE =
        "Хранилище подключений недоступно. Настройки этой сессии действуют до остановки службы.";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SecureRandom random = new SecureRandom();
    private final Path path;
    private final SecretKeySpec key;
    private final String storageMessage;
    private final String deviceKey;
    private Path temporaryDevices;
    private State state;

    LlmStore(
        @Value("${HARNESS_LLM_STORAGE_FILE:}") String filename,
        @Value("${HARNESS_LLM_STORAGE_KEY:}") String storageKey
    ) {
        Path candidatePath = null;
        SecretKeySpec candidateKey = null;
        String warning = null;
        State loaded = empty();
        if (!filename.isBlank() || !storageKey.isBlank()) {
            try {
                byte[] decoded = Base64.getUrlDecoder().decode(storageKey);
                if (decoded.length != 32 || filename.isBlank()) {
                    throw new IllegalArgumentException("Invalid storage configuration");
                }
                candidatePath = Path.of(filename).toAbsolutePath();
                candidateKey = new SecretKeySpec(decoded, "AES");
                if (Files.notExists(candidatePath)) {
                    write(candidatePath, candidateKey, loaded);
                } else {
                    loaded = read(candidatePath, candidateKey);
                }
            } catch (IOException | GeneralSecurityException | IllegalArgumentException | JacksonException exception) {
                candidatePath = null;
                candidateKey = null;
                warning = STORAGE_MESSAGE;
            }
        }
        path = candidatePath;
        key = candidateKey;
        storageMessage = warning;
        state = loaded;
        deviceKey = createDeviceKey(candidateKey);
    }

    synchronized State snapshot() {
        return state;
    }

    synchronized void update(UnaryOperator<State> operation) {
        State next = operation.apply(state);
        if (path != null) {
            try {
                write(path, key, next);
            } catch (IOException | GeneralSecurityException | JacksonException exception) {
                throw new LlmProblem(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable",
                    "Harness не смог сохранить настройки подключений.");
            }
        }
        state = next;
    }

    @Override
    public byte[] sealTelegramToken(String token) throws GeneralSecurityException {
        return seal(token, TELEGRAM_PURPOSE);
    }

    @Override
    public String openTelegramToken(byte[] sealed) throws GeneralSecurityException {
        return open(sealed, TELEGRAM_PURPOSE);
    }

    @Override
    public byte[] sealCalendarCredentials(String credentials) throws GeneralSecurityException {
        return seal(credentials, CALENDAR_PURPOSE);
    }

    @Override
    public String openCalendarCredentials(byte[] sealed) throws GeneralSecurityException {
        return open(sealed, CALENDAR_PURPOSE);
    }

    private byte[] seal(String token, String purpose) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] ciphertext = credentialCipher(Cipher.ENCRYPT_MODE, nonce, purpose).doFinal(token.getBytes(StandardCharsets.UTF_8));
        return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
    }

    private String open(byte[] sealed, String purpose) throws GeneralSecurityException {
        if (sealed.length < NONCE_BYTES + TAG_BITS / 8) throw new GeneralSecurityException("Invalid credential");
        byte[] nonce = java.util.Arrays.copyOf(sealed, NONCE_BYTES);
        byte[] clear = credentialCipher(Cipher.DECRYPT_MODE, nonce, purpose).doFinal(sealed, nonce.length, sealed.length - nonce.length);
        return new String(clear, StandardCharsets.UTF_8);
    }

    private Cipher credentialCipher(int mode, byte[] nonce, String purpose) throws GeneralSecurityException {
        if (!persistent()) throw new GeneralSecurityException("Persistent credential storage is unavailable");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    boolean persistent() {
        return path != null;
    }

    String storageMessage() {
        return storageMessage;
    }

    synchronized Path deviceDirectory() {
        return deviceRoot().resolve("active");
    }

    synchronized Path deviceRoot() {
        if (path != null) {
            return path.resolveSibling("llm-chatgpt-device");
        }
        if (temporaryDevices == null) {
            try {
                temporaryDevices = Files.createTempDirectory("harness-chatgpt-");
            } catch (IOException exception) {
                throw new LlmProblem(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable",
                    "Harness не смог создать хранилище сессии ChatGPT.");
            }
        }
        return temporaryDevices;
    }

    String deviceKey() {
        return deviceKey;
    }

    private String createDeviceKey(SecretKeySpec storageKey) {
        byte[] value = new byte[32];
        if (storageKey == null) {
            random.nextBytes(value);
        } else {
            try {
                var mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(storageKey.getEncoded(), "HmacSHA256"));
                value = mac.doFinal("graph-harness/litellm-chatgpt".getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException exception) {
                throw new IllegalStateException("Unable to derive the ChatGPT storage key", exception);
            }
        }
        return Base64.getEncoder().encodeToString(value);
    }

    @PreDestroy
    synchronized void cleanSession() {
        if (temporaryDevices != null) {
            ChatGptDeviceSession.erase(temporaryDevices);
        }
    }

    private State read(Path source, SecretKeySpec encryptionKey) throws IOException, GeneralSecurityException {
        byte[] data = Files.readAllBytes(source);
        if (data.length <= 1 + NONCE_BYTES || (data[0] != FIRST_VERSION && data[0] != FILE_VERSION)) {
            throw new IOException("Unrecognized storage format");
        }
        var payload = ByteBuffer.wrap(data);
        payload.get();
        var nonce = new byte[NONCE_BYTES];
        payload.get(nonce);
        byte[] decrypted = cipher(Cipher.DECRYPT_MODE, encryptionKey, nonce, data[0])
            .doFinal(data, payload.position(), payload.remaining());
        State restored = json.readValue(decrypted, State.class);
        if (restored == null || restored.hostId() == null || !restored.hostId().startsWith("urn:uuid:")) {
            throw new IOException("Missing host identifier");
        }
        return restored;
    }

    private void write(Path target, SecretKeySpec encryptionKey, State next)
        throws IOException, GeneralSecurityException {
        var nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        var encrypted = cipher(Cipher.ENCRYPT_MODE, encryptionKey, nonce, FILE_VERSION).doFinal(json.writeValueAsBytes(next));
        var payload = ByteBuffer.allocate(1 + nonce.length + encrypted.length)
            .put(FILE_VERSION).put(nonce).put(encrypted).array();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "harness-llm-", ".tmp");
        try {
            Files.write(temporary, payload);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Cipher cipher(int mode, SecretKeySpec key, byte[] nonce, byte version) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(new byte[] {version});
        return cipher;
    }

    private static State empty() {
        return new State("urn:uuid:" + UUID.randomUUID(), List.of(), List.of());
    }

    @JsonIgnoreProperties("chatGpt")
    record State(String hostId, List<ApiKey> keys, List<LlmSettings.Role> roles) {
        State {
            keys = keys == null ? List.of() : List.copyOf(keys);
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    record ApiKey(String id, String label, String secret, LlmSettings.Provider provider) {
        ApiKey {
            provider = provider == null ? LlmSettings.Provider.OPENAI : provider;
        }

        @Override
        public String toString() {
            return "API key profile " + id;
        }
    }
}
