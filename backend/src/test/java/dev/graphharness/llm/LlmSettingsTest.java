package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LlmSettingsTest {
    @TempDir
    private Path directory;

    @Test
    void signsOutOfTheProxyWithoutDiscardingTheRoleAssignment() throws Exception {
        var store = new LlmStore(directory.resolve("settings").toString(), Base64.getUrlEncoder().encodeToString(new byte[32]));
        var launcher = new LiteLlmProcess("", "");
        var proxy = new ManagedLiteLlm(launcher, store);
        var device = new ChatGptDeviceSession(store, launcher, proxy);
        var settings = new LlmSettings(store, device, proxy);
        var token = Files.createDirectories(store.deviceDirectory()).resolve("auth.json");
        Files.writeString(token, "fixture");
        var role = settings.saveRole(UUID.randomUUID(), "Reviewer", "chatgpt-plus", "gpt-test");

        assertThat(settings.snapshot().connections().getFirst().connected()).isTrue();
        settings.removeConnection("chatgpt-plus");

        assertThat(token).doesNotExist();
        assertThat(settings.snapshot().roles()).containsExactly(role);
        assertThat(settings.snapshot().connections().getFirst().connected()).isFalse();

        settings.forgetChatGpt();

        var disconnected = settings.snapshot().roles().getFirst();
        assertThat(disconnected.name()).isEqualTo("Reviewer");
        assertThat(disconnected.connectionId()).isNull();
    }
}
