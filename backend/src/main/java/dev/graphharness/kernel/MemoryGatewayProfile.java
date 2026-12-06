package dev.graphharness.kernel;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.attribute.PosixFilePermission.GROUP_WRITE;
import static java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import org.springframework.core.env.Environment;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class MemoryGatewayProfile {
    private static final String URL = "HARNESS_MEMORY_GATEWAY_URL";
    private static final String TOKEN = "HARNESS_MEMORY_GATEWAY_TOKEN";
    private static final String MODEL = "HARNESS_MEMORY_EMBEDDING_MODEL";
    private static final int MAX_BYTES = 16_384;
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    static GatewayMemoryEmbedder open(Environment env, String ownerToken) {
        if (env.containsProperty(URL) || env.containsProperty(TOKEN) || env.containsProperty(MODEL)) {
            return new GatewayMemoryEmbedder(env.getProperty(URL, ""), env.getProperty(TOKEN, ""),
                env.getProperty(MODEL, ""), ownerToken);
        }
        var directory = env.getProperty("HARNESS_DATA_DIR", "");
        if (!directory.isBlank()) {
            var path = Path.of(directory).resolve("memory-gateway.json");
            if (!Files.notExists(path, NOFOLLOW_LINKS)) return read(path, ownerToken);
        }
        return new GatewayMemoryEmbedder("", "", "", ownerToken);
    }

    private static GatewayMemoryEmbedder read(Path path, String ownerToken) {
        try {
            if (!Files.isDirectory(path.getParent(), NOFOLLOW_LINKS) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("Expected a regular memory-gateway.json in the service data directory");
            }
            var views = path.getFileSystem().supportedFileAttributeViews();
            if (views.contains("posix")) {
                var file = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
                var parent = Files.readAttributes(path.getParent(), PosixFileAttributes.class, NOFOLLOW_LINKS);
                if (!PosixFilePermissions.fromString("rwx------").containsAll(file.permissions())
                        || !file.owner().equals(parent.owner()) || parent.permissions().contains(GROUP_WRITE)
                        || parent.permissions().contains(OTHERS_WRITE)) {
                    throw new IllegalArgumentException("Keep memory-gateway.json private to the service owner");
                }
            }
            if (views.contains("unix") && !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS))) {
                throw new IllegalArgumentException("Expected a single link to memory-gateway.json");
            }
            try (var source = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                var bytes = source.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("memory-gateway.json is too large");
                var config = JSON.readTree(bytes);
                return new GatewayMemoryEmbedder(field(config, "url"), field(config, "token"), field(config, "model"), ownerToken);
            }
        } catch (IOException | JacksonException | SecurityException invalid) {
            // Parser errors can include the token or the source line.
            throw new IllegalArgumentException("Could not read memory-gateway.json; check its JSON and permissions");
        }
    }

    private static String field(JsonNode config, String name) {
        var field = config.path(name);
        if (!field.isString() || field.stringValue().isBlank()) {
            throw new IllegalArgumentException("Expected a nonempty string for " + name + " in memory-gateway.json");
        }
        return field.stringValue();
    }
}
