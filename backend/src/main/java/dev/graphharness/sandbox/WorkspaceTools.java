package dev.graphharness.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Bind the copy, grants and selected skill IDs from the current kernel session. */
public final class WorkspaceTools {
    private static final String IMAGE = "public.ecr.aws/docker/library/python@sha256:9ef1a599f863231c3d91e941389bfdc4a2d6070557243d54df1a4e57015b960e";
    public static final int MAX_DOCUMENT_BYTES = 24_000;
    private static final JsonMapper JSON = new JsonMapper();
    private final ContainerRunner runner;
    private final Path copy;
    private final Set<String> permissions;
    private final List<String> skills;
    private final List<String> roots;

    public WorkspaceTools(ContainerRunner runner, Path copy, Set<String> permissions, List<String> skills) {
        this(runner,copy,permissions,skills,List.of("."));
    }

    public WorkspaceTools(ContainerRunner runner, Path copy, Set<String> permissions, List<String> skills,
                          List<String> roots) {
        this.roots = List.copyOf(roots);
        this.runner = runner;
        this.copy = copy;
        this.permissions = Set.copyOf(permissions);
        this.skills = List.copyOf(skills);
    }

    public JsonNode tree(String directory) throws IOException, InterruptedException {
        return invoke("file_tree", Map.of("path",directory));
    }
    public JsonNode read(String file) throws IOException, InterruptedException {
        var result = invoke("file_read", Map.of("path",file,"skills",skills,"scopeRoot",scopeRoot(file)));
        result.path("skills").forEach(skill -> validateSkill(skill.path("name").asString(""), skill.path("text").asString("")));
        return result;
    }
    public JsonNode edit(String file,String previous,String replacement) throws IOException, InterruptedException {
        return invoke("file_edit", Map.of("path",file,"before",previous,"after",replacement));
    }

    public JsonNode edit(String file, String previous, String replacement, String expectedDigest)
            throws IOException, InterruptedException {
        return invoke("file_edit", Map.of("path", file, "before", previous, "after", replacement,
            "expectedDigest", expectedDigest));
    }

    public JsonNode create(String file, String before, String contents) throws IOException, InterruptedException {
        int separator = file.lastIndexOf('/');
        scopeRoot(separator < 0 ? "." : file.substring(0, separator));
        return invoke("file_edit", Map.of("path", file, "before", before, "after", contents, "expectMissing", true));
    }

    public static boolean hasProjectSkill(Path project, String name) {
        if (!name.matches("[a-z0-9][a-z0-9-]{0,63}")) return false;
        try {
            Path root = project.toAbsolutePath().normalize();
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
                return false;
            }
            Path directory = root;
            for (String segment : List.of(".agents", "skills", name)) {
                directory = directory.resolve(segment);
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.toRealPath().startsWith(root)) {
                    return false;
                }
            }
            Path file = directory.resolve("SKILL.md");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root)) {
                return false;
            }
            try (var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = source.readNBytes(MAX_DOCUMENT_BYTES + 1);
                if (bytes.length > MAX_DOCUMENT_BYTES) return false;
                String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                validateSkill(name, text);
                return true;
            }
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return false;
        }
    }

    public static void validateSkill(String name, String rawText) {
        String text = rawText.replace("\r\n","\n");
        var header = java.util.regex.Pattern.compile("\\A---\\n(.*?)\\n---(?:\\n|\\z)",
                java.util.regex.Pattern.DOTALL).matcher(text);
        if (!header.find()) throw new IllegalArgumentException("Missing SKILL.md front matter");
        var limits = new LoaderOptions();
        limits.setAllowDuplicateKeys(false);
        limits.setMaxAliasesForCollections(0);
        limits.setNestingDepthLimit(8);
        Object fields;
        try {
            fields = new Yaml(new SafeConstructor(limits)).load(header.group(1));
        } catch (org.yaml.snakeyaml.error.YAMLException invalid) {
            throw new IllegalArgumentException("Invalid SKILL.md front matter");
        }
        if (!(fields instanceof Map<?,?> metadata) || !name.equals(metadata.get("name"))
                || !(metadata.get("description") instanceof String description) || description.isBlank()) {
            throw new IllegalArgumentException("Invalid SKILL.md name or description");
        }
    }

    private String scopeRoot(String path) {
        return roots.stream().filter(root -> ".".equals(root) || path.equals(root) || path.startsWith(root + "/"))
                .min(java.util.Comparator.comparingInt(String::length)).orElseThrow(SecurityException::new);
    }

    private JsonNode invoke(String operation,Map<String,?> input) throws IOException, InterruptedException {
        if (!permissions.contains(operation)) throw new SecurityException("File operation denied");
        scopeRoot((String)input.get("path"));
        String payload = JSON.writeValueAsString(input);
        if (payload.getBytes(StandardCharsets.UTF_8).length > 60000) throw new IllegalArgumentException("Request too large");
        try (var source = WorkspaceTools.class.getResourceAsStream("/sandbox/workspace.py")) {
            if (source == null) throw new IOException("Missing workspace helper");
            var arguments = List.of("-I","-S","-c",new String(source.readAllBytes(),StandardCharsets.UTF_8),operation,payload);
            var result = runner.execute(copy, IMAGE, "python3", arguments, Duration.ofSeconds(15), !"file_edit".equals(operation));
            if (result.timedOut() || result.truncated()) throw new IOException("Workspace operation exceeded limit");
            if (result.exitCode() == 2) throw new IllegalArgumentException(result.output().strip());
            if (result.exitCode() != 0) throw new IOException("Workspace helper failed");
            return JSON.readTree(result.output());
        }
    }
}
