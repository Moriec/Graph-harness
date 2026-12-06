package dev.graphharness.kernel;

import dev.graphharness.llm.LlmSettings;
import dev.graphharness.sandbox.WorkspaceTools;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
final class ProjectPresetReferenceAccess implements PresetReferenceAccess {
    private static final int MAX_GRANT_BYTES = 64_000;
    private final JsonMapper json = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();
    private final LlmSettings settings;
    private final McpTools mcp;
    private final Path grantFile;

    ProjectPresetReferenceAccess(LlmSettings settings, McpTools mcp,
            @Value("${HARNESS_PRESET_CONNECTION_GRANTS_FILE:}") String grantFile) {
        this.settings = settings;
        this.mcp = mcp;
        this.grantFile = grantFile.isBlank() ? null : Path.of(grantFile).toAbsolutePath();
    }

    @Override
    public boolean canUse(KernelModels.Project project, PresetModels.Reference reference) {
        return switch (reference.type()) {
            case "connection" -> hasConnectionGrant(project.id(), reference.key())
                && settings.hasAvailableConnection(reference.key());
            case "skill" -> project.directory() != null
                && WorkspaceTools.hasProjectSkill(Path.of(project.directory()), reference.key());
            case "mcp" -> mcp.registeredFor(project.id(), reference.key());
            default -> false;
        };
    }

    @Override
    public boolean hasModel(String connectionId, String model) {
        return settings.hasAvailableModel(connectionId, model);
    }

    private boolean hasConnectionGrant(String projectId, String id) {
        if (grantFile == null || !Files.isRegularFile(grantFile, LinkOption.NOFOLLOW_LINKS)) return false;
        try (var source = Files.newInputStream(grantFile, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = source.readNBytes(MAX_GRANT_BYTES + 1);
            if (bytes.length > MAX_GRANT_BYTES) return false;
            var project = json.readTree(bytes).path(projectId);
            return project.isArray() && project.valueStream().anyMatch(grant -> id.equals(grant.stringValue()));
        } catch (IOException | JacksonException | SecurityException unavailable) {
            return false;
        }
    }
}
