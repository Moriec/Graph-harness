package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LlmStoreTest {
    private static final byte[] KEY = new byte[32];
    private static final String STORAGE_KEY = Base64.getUrlEncoder().encodeToString(KEY);

    @TempDir
    private Path directory;

    @Test
    void restoresCredentialsAndRoleAssignmentsAcrossRestartsWithoutStoringPlaintext() throws Exception {
        var filename = directory.resolve("llm.enc");
        var first = new LlmStore(filename.toString(), STORAGE_KEY);
        var role = new LlmSettings.Role(UUID.randomUUID(), "Test role", "test-project", "claude-test");
        first.update(state -> new LlmStore.State(state.hostId(),
            List.of(new LlmStore.ApiKey("test-project", "Test", "private-api-key", LlmSettings.Provider.ANTHROPIC)), List.of(role)));

        var restarted = new LlmStore(filename.toString(), STORAGE_KEY);

        assertThat(restarted.persistent()).isTrue();
        assertThat(restarted.deviceKey()).isEqualTo(first.deviceKey()).isNotEqualTo(STORAGE_KEY);
        assertThat(restarted.snapshot().hostId()).isEqualTo(first.snapshot().hostId());
        assertThat(restarted.snapshot().roles()).containsExactly(role);
        assertThat(restarted.snapshot().keys()).containsExactlyElementsOf(first.snapshot().keys());
        assertThat(new String(Files.readAllBytes(filename), StandardCharsets.ISO_8859_1))
            .doesNotContain("private-api-key", "Test role");
    }

    @Test
    void opensThePreviousVaultAndKeepsItsOpenAiKeyAndRoles() throws Exception {
        var filename = directory.resolve("legacy.enc");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = new byte[12];
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(KEY, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(new byte[]{1});
        byte[] legacy = cipher.doFinal("""
            {"hostId":"urn:uuid:legacy-host","chatGpt":{"accessToken":"old-siwc-token"},
             "keys":[{"id":"legacy","label":"Existing project","secret":"legacy-api-key"}],
             "roles":[{"id":"e3fde769-77b2-4cba-bc38-dff575d5d8a3","name":"Developer","connectionId":"legacy","model":"gpt-test"}]}
            """.getBytes(StandardCharsets.UTF_8));
        Files.write(filename, ByteBuffer.allocate(1 + nonce.length + legacy.length).put((byte) 1).put(nonce).put(legacy).array());

        var store = new LlmStore(filename.toString(), STORAGE_KEY);

        assertThat(store.persistent()).isTrue();
        assertThat(store.snapshot().keys()).containsExactly(
            new LlmStore.ApiKey("legacy", "Existing project", "legacy-api-key", LlmSettings.Provider.OPENAI));
        assertThat(store.snapshot().roles().getFirst().model()).isEqualTo("gpt-test");
    }

    @Test
    void preservesAnUnreadableStoreWhileOfferingOnlySessionStorage() throws Exception {
        var filename = directory.resolve("llm.enc");
        byte[] existing = {42, 12, 12};
        Files.write(filename, existing);

        var store = new LlmStore(filename.toString(), STORAGE_KEY);
        var draft = new LlmSettings.Role(UUID.randomUUID(), "Session only", null, null);
        store.update(state -> new LlmStore.State(state.hostId(), List.of(), List.of(draft)));

        assertThat(store.persistent()).isFalse();
        assertThat(store.storageMessage()).isNotBlank();
        assertThat(store.snapshot().roles()).containsExactly(draft);
        assertThat(Files.readAllBytes(filename)).containsExactly(existing);
    }
}
