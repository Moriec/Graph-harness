package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=test-token")
class PresetMcpReferenceTest {
    @TempDir static Path data;
    @Autowired PresetReferenceAccess references;

    @DynamicPropertySource
    static void ownerConfiguration(DynamicPropertyRegistry properties) throws IOException {
        var registry = Files.writeString(data.resolve("mcp.json"), """
            {"fixture":{"url":"http://127.0.0.1:8809/mcp","projects":["permitted-project"]}}
            """);
        properties.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("kernel.sqlite").toString());
        properties.add("HARNESS_MCP_CONFIG_FILE", registry::toString);
    }

    @Test
    void sharesTheProductionMcpRegistrationWithoutContactingTheServer() {
        var registered = new PresetModels.Reference("entry", "mcp", "fixture");
        var missing = new PresetModels.Reference("entry", "mcp", "missing");
        var permitted = new KernelModels.Project("permitted-project", "repository", null, null);
        var foreign = new KernelModels.Project("other-project", "repository", null, null);
        assertThat(references.canUse(permitted, registered)).isTrue();
        assertThat(references.canUse(foreign, registered)).isFalse();
        assertThat(references.canUse(permitted, missing)).isFalse();
    }
}
