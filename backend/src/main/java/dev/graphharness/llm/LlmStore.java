package dev.graphharness.llm;

import java.io.IOException;
import java.nio.ByteBuffer;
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
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class LlmStore {
    private static final byte FILE_VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String STORAGE_MESSAGE =
        "Хранилище подключений недоступно. Настройки этой сессии действуют до остановки службы.";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SecureRandom random = new SecureRandom();
    private final Path path;
    private final SecretKeySpec key;
    private final String storageMessage;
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

    boolean persistent() {
        return path != null;
    }

    String storageMessage() {
        return storageMessage;
    }

    private State read(Path source, SecretKeySpec encryptionKey) throws IOException, GeneralSecurityException {
        byte[] data = Files.readAllBytes(source);
        if (data.length <= 1 + NONCE_BYTES || data[0] != FILE_VERSION) {
            throw new IOException("Unrecognized storage format");
        }
        var payload = ByteBuffer.wrap(data);
        payload.get();
        var nonce = new byte[NONCE_BYTES];
        payload.get(nonce);
        byte[] decrypted = cipher(Cipher.DECRYPT_MODE, encryptionKey, nonce)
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
        var encrypted = cipher(Cipher.ENCRYPT_MODE, encryptionKey, nonce).doFinal(json.writeValueAsBytes(next));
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

    private static Cipher cipher(int mode, SecretKeySpec key, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(new byte[] {FILE_VERSION});
        return cipher;
    }

    private static State empty() {
        return new State("urn:uuid:" + UUID.randomUUID(), null, List.of(), List.of());
    }

    record State(String hostId, ChatGptOAuth.Session chatGpt, List<ApiKey> keys, List<LlmSettings.Role> roles) {
        State {
            keys = keys == null ? List.of() : List.copyOf(keys);
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    record ApiKey(String id, String label, String secret) {
        @Override
        public String toString() {
            return "API key profile " + id;
        }
    }
}
