package dev.graphharness.kernel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

/** A run's writable files and trusted Git metadata are sibling directories. */
public final class RunWorkspace {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int PATCH_LIMIT = 8 * 1024 * 1024;
    private static final Object[] LOCKS = java.util.stream.IntStream.range(0,32).mapToObj(i -> new Object()).toArray();
    private final Path runs;

    public RunWorkspace(Path data) { this.runs = data.toAbsolutePath().normalize().resolve("runs"); }
    private record Manifest(String projectId,String runId,String base,String branch) {}

    /** Caller resolves project and run together using the scoped kernel store. */
    public Checkout prepare(KernelModels.Project project,KernelModels.Run run) throws IOException,InterruptedException {
        if (!"repository".equals(project.kind()) || project.directory() == null || run.gitBase() == null
                || !run.gitBase().matches("[a-f0-9]{40}|[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Expected a repository run with a pinned commit");
        }
        String id = UUID.fromString(run.id()).toString();
        Path destination = runs.resolve(id);
        synchronized (LOCKS[Math.floorMod(id.hashCode(),LOCKS.length)]) {
            Files.createDirectories(runs);
            if (!Files.exists(destination)) create(project,run,destination);
            Manifest manifest = JSON.readValue(Files.readString(destination.resolve("manifest.json")),Manifest.class);
            if (!manifest.runId().equals(run.id()) || !manifest.projectId().equals(project.id())
                    || !manifest.base().equals(run.gitBase())) throw new IOException("Workspace identity mismatch");
            return new Checkout(destination,manifest.base(),manifest.branch());
        }
    }

    private void create(KernelModels.Project project,KernelModels.Run run,Path destination)
            throws IOException,InterruptedException {
        Path staging = Files.createTempDirectory(runs,"prepare-");
        try {
            var checkout = new Checkout(staging,run.gitBase(),null);
            Files.createDirectory(checkout.copy());
            var source = Path.of(project.directory()).toRealPath();
            git(staging,null,List.of("clone","--bare","--local","--no-hardlinks","--template=","--",
                    source.toString(),staging.resolve("git").toString()),4096);
            checkout.invoke(null,List.of("read-tree","--reset","-u",run.gitBase()),4096);
            // Capture the branch of the pinned checkout only if its tip is still the run base.
            String branch = new String(git(staging,null,List.of("-C",source.toString(),"rev-parse","--symbolic-full-name","HEAD"),
                    4096),StandardCharsets.UTF_8).strip();
            if (!(branch.equals("HEAD") || branch.startsWith("refs/heads/")) || !run.gitBase().equals(new String(
                    checkout.invoke(null,List.of("rev-parse","--verify",branch),4096),StandardCharsets.UTF_8).strip())) branch = null;
            Files.writeString(staging.resolve("manifest.json"),JSON.writeValueAsString(
                    new Manifest(project.id(),run.id(),run.gitBase(),branch)));
            Files.move(staging,destination,StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (Files.exists(staging)) {
                try (var files = Files.walk(staging)) {
                    for (Path child : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(child);
                }
            }
        }
    }

    public record Checkout(Path directory,String base,String branch) {
        public Path copy() { return directory.resolve("work"); }

        // All service-side mutations and snapshots of a run use the same lock.
        public Object lock() { return LOCKS[Math.floorMod(directory.hashCode(),LOCKS.length)]; }

        /** Capture tracked and new non-ignored files with a private temporary index. */
        public byte[] capturePatch() throws IOException,InterruptedException {
            synchronized (lock()) { return captureLocked(); }
        }

        private byte[] captureLocked() throws IOException,InterruptedException {
            try (var entries = Files.walk(copy())) {
                if (entries.anyMatch(p -> ".git".equalsIgnoreCase(p.getFileName().toString()))) {
                    throw new IOException("Nested Git metadata is outside the patch scope");
                }
            }
            Path temp = Files.createTempDirectory(directory,"index-");
            Path index = temp.resolve("index");
            try {
                invoke(index,List.of("read-tree",base),4096);
                String indexEntries = new String(invoke(index,List.of("ls-files","--stage"),PATCH_LIMIT),StandardCharsets.UTF_8);
                if (indexEntries.lines().anyMatch(line -> line.startsWith("160000 "))) throw new IOException("Submodule patch capture is unsupported");
                invoke(index,List.of("add","-A","--","."),4096);
                return invoke(index,List.of("diff","--cached","--binary","--full-index","--no-ext-diff",
                        "--no-textconv",base,"--","."),PATCH_LIMIT);
            } finally {
                Files.deleteIfExists(temp.resolve("index.lock"));
                Files.deleteIfExists(index);
                Files.deleteIfExists(temp);
            }
        }

        private byte[] invoke(Path index,List<String> args,int limit) throws IOException,InterruptedException {
            var argv = new ArrayList<>(List.of("--git-dir=" + directory.resolve("git"),"--work-tree=" + copy()));
            argv.addAll(args);
            return git(copy(),index,argv,limit);
        }
    }

    private static byte[] git(Path cwd,Path index,List<String> args,int limit) throws IOException,InterruptedException {
        String nullFile = System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null";
        var argv = new ArrayList<>(List.of("git","-c","core.hooksPath=" + nullFile,"-c","core.autocrlf=false",
                "-c","core.fsmonitor=false","-c","core.attributesFile=" + nullFile));
        argv.addAll(args);
        var pb = new ProcessBuilder(argv).directory(cwd.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = pb.environment();
        env.keySet().removeIf(k -> k.toUpperCase(java.util.Locale.ROOT).startsWith("GIT_"));
        env.put("GIT_CONFIG_NOSYSTEM","1");
        env.put("GIT_CONFIG_GLOBAL",nullFile);
        env.put("GIT_TERMINAL_PROMPT","0");
        if (index != null) env.put("GIT_INDEX_FILE",index.toString());
        var process = pb.start();
        var output = new ByteArrayOutputStream();
        var failure = new java.util.concurrent.atomic.AtomicReference<IOException>();
        var reader = Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = stream.read(chunk)) != -1;) {
                    if (output.size()+n > limit) throw new IOException("Git output exceeds limit");
                    output.write(chunk,0,n);
                }
            } catch (IOException e) {
                failure.set(e);
                process.destroyForcibly();
            }
        });
        try {
            if (!process.waitFor(45,TimeUnit.SECONDS)) throw new IOException("Git operation timed out");
            if (!reader.join(Duration.ofSeconds(2))) throw new IOException("Git output did not close");
            if (failure.get() != null) throw failure.get();
            if (process.exitValue() != 0) throw new IOException("Git failed preparing the run checkout or patch");
            return output.toByteArray();
        } finally {
            process.destroyForcibly();
        }
    }
}
