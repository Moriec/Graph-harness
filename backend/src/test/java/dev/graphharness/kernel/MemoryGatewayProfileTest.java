package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class MemoryGatewayProfileTest {
    @TempDir Path directory;
    private static final String CONFIG = """
        {"url":"http://127.0.0.1:8081","token":"private-test-key","model":"profile-model"}
        """;

    private MockEnvironment environment() {
        return new MockEnvironment().withProperty("HARNESS_DATA_DIR", directory.toString());
    }

    private GatewayMemoryEmbedder load(MockEnvironment env) {
        return new TurnConfiguration().memoryEmbedder(env, "owner-test-key");
    }

    private Path config(String content) throws Exception {
        var path = Files.writeString(directory.resolve("memory-gateway.json"), content);
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
        return path;
    }

    @Test void loadsTheProfileOnStartupAndPreservesTheUnconfiguredDefault() throws Exception {
        try (var disabled = load(environment())) {
            assertThatThrownBy(() -> disabled.embed("test", true)).hasMessageContaining("not configured");
        }
        config(CONFIG);
        try (var gateway = load(environment())) {
            assertThat(gateway.model()).isEqualTo("profile-model");
        }
    }

    @Test void environmentTakesPrecedenceWithoutMixingSources() throws Exception {
        config(CONFIG);
        var explicit = environment().withProperty("HARNESS_MEMORY_GATEWAY_URL", "http://127.0.0.1:8000");
        assertThatThrownBy(() -> load(explicit)).hasMessageContaining("dedicated credential");
        explicit.withProperty("HARNESS_MEMORY_EMBEDDING_MODEL", "env-model")
            .withProperty("HARNESS_MEMORY_GATEWAY_TOKEN", "env-key");
        try (var gateway = load(explicit)) {
            assertThat(gateway.model()).isEqualTo("env-model");
        }
        try (var disabled = load(environment().withProperty("HARNESS_MEMORY_GATEWAY_URL", ""))) {
            assertThatThrownBy(() -> disabled.embed("test", true)).hasMessageContaining("not configured");
        }
    }

    @Test void rejectsExposedFilesAndLinksOnPosix() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        var file = config(CONFIG);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> load(environment())).isInstanceOf(IllegalArgumentException.class);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        var target = Files.move(file, directory.resolve("original"));
        Files.createSymbolicLink(file, target);
        assertThatThrownBy(() -> load(environment())).isInstanceOf(IllegalArgumentException.class);
        Files.delete(file);
        Files.createLink(file, target);
        assertThatThrownBy(() -> load(environment())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsMalformedOrUnsafeProfileWithoutLeakingCredentials() throws Exception {
        for (String text : new String[]{CONFIG.replace("private-test-key", "owner-test-key"),
                CONFIG.replace("127.0.0.1", "example.org"), CONFIG.replace("http://127.0.0.1:8081", ""),
                CONFIG.replace("http://127.0.0.1:8081", "http://private-test-key%zz"),
                CONFIG.replace("\"private-test-key\"", "private-test-key")}) {
            config(text);
            assertThatThrownBy(() -> load(environment())).isInstanceOf(IllegalArgumentException.class)
                .hasNoCause().hasMessageNotContaining("private-test-key").hasMessageNotContaining("owner-test-key");
        }
    }
}
