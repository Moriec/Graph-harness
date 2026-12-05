package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LlmStoreTest {
    @TempDir
    private Path directory;

    @Test
    void restoresCredentialsAndRoleAssignmentsAcrossRestartsWithoutStoringPlaintext() throws Exception {
        var filename = directory.resolve("llm.enc");
        String key = Base64.getUrlEncoder().encodeToString(new byte[32]);
        var first = new LlmStore(filename.toString(), key);
        var role = new LlmSettings.Role(UUID.randomUUID(), "Test role", "test-project", "gpt-test");
        Instant expiry = Instant.parse("2026-12-05T10:00:00Z");
        first.update(state -> new LlmStore.State(state.hostId(),
            new ChatGptOAuth.Session("client", "subject", "private-access", "private-refresh", "private-identity", expiry, false),
            List.of(new LlmStore.ApiKey("test-project", "Test", "private-api-key")), List.of(role)));

        var restarted = new LlmStore(filename.toString(), key);

        assertThat(restarted.persistent()).isTrue();
        assertThat(restarted.snapshot().hostId()).isEqualTo(first.snapshot().hostId());
        assertThat(restarted.snapshot().roles()).containsExactly(role);
        assertThat(restarted.snapshot().chatGpt().expiresAt()).isEqualTo(expiry);
        assertThat(restarted.snapshot().keys().getFirst().secret()).isEqualTo("private-api-key");
        assertThat(new String(Files.readAllBytes(filename), StandardCharsets.ISO_8859_1))
            .doesNotContain("private-access", "private-refresh", "private-identity", "private-api-key", "Test role");
    }

    @Test
    void preservesAnUnreadableStoreWhileOfferingOnlySessionStorage() throws Exception {
        var filename = directory.resolve("llm.enc");
        byte[] existing = {42, 12, 12};
        Files.write(filename, existing);

        var store = new LlmStore(filename.toString(), Base64.getUrlEncoder().encodeToString(new byte[32]));
        var draft = new LlmSettings.Role(UUID.randomUUID(), "Session only", null, null);
        store.update(state -> new LlmStore.State(state.hostId(), null, List.of(), List.of(draft)));

        assertThat(store.persistent()).isFalse();
        assertThat(store.storageMessage()).isNotBlank();
        assertThat(store.snapshot().roles()).containsExactly(draft);
        assertThat(Files.readAllBytes(filename)).containsExactly(existing);
    }
}
