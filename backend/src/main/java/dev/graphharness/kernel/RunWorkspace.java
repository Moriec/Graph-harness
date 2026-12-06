package dev.graphharness.kernel;

import dev.graphharness.sandbox.WorkspaceTools;
import dev.graphharness.turn.TurnLoop.Call;
import dev.graphharness.turn.TurnLoop.ToolFailure;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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
            RepositoryGit.run(staging,null,List.of("clone","--bare","--local","--no-hardlinks","--template=","--",
                    source.toString(),staging.resolve("git").toString()),4096);
            checkout.invoke(null,List.of("read-tree","--reset","-u",run.gitBase()),4096);
            // Capture the branch of the pinned checkout only if its tip is still the run base.
            String branch = new String(RepositoryGit.run(staging,null,List.of("-C",source.toString(),"rev-parse","--symbolic-full-name","HEAD"),
                    4096),StandardCharsets.UTF_8).strip();
            if (!(branch.equals("HEAD") || branch.startsWith("refs/heads/")) || !run.gitBase().equals(new String(
                    checkout.invoke(null,List.of("rev-parse","--verify",branch),4096),StandardCharsets.UTF_8).strip())) branch = null;
            Files.writeString(staging.resolve("manifest.json"),JSON.writeValueAsString(
                    new Manifest(project.id(),run.id(),run.gitBase(),branch)));
            Files.move(staging,destination,StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (Files.exists(staging)) {
                deleteTree(staging);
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

        /** Rebuild the pinned tree plus exactly the published bytes. Ignored files in work are never copied. */
        public VerificationCopy verificationCopy(byte[] patch) throws IOException, InterruptedException {
            Path root = Files.createTempDirectory(directory, "verify-");
            var snapshot = new VerificationCopy(root);
            boolean ready = false;
            try {
                Path work = Files.createDirectory(snapshot.copy());
                Path index = root.resolve("index");
                Path patchFile = Files.write(root.resolve("changes.patch"), patch);
                var prefix = List.of("--git-dir=" + directory.resolve("git"), "--work-tree=" + work);
                var checkout = new ArrayList<>(prefix);
                checkout.addAll(List.of("read-tree", base));
                RepositoryGit.run(work, index, checkout, 4096);
                var apply = new ArrayList<>(prefix);
                apply.addAll(List.of("apply", "--cached", "--binary", "--whitespace=nowarn", "--", patchFile.toString()));
                RepositoryGit.run(work, index, apply, 4096);
                var materialize = new ArrayList<>(prefix);
                materialize.addAll(List.of("checkout-index", "--all", "--force"));
                RepositoryGit.run(work, index, materialize, 4096);
                ready = true;
                return snapshot;
            } finally {
                if (!ready) snapshot.close();
            }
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
                return stageAndDiff(copy(), index);
            } finally {
                Files.deleteIfExists(temp.resolve("index.lock"));
                Files.deleteIfExists(index);
                Files.deleteIfExists(temp);
            }
        }

        private byte[] invoke(Path index,List<String> args,int limit) throws IOException,InterruptedException {
            return invoke(copy(), index, args, limit);
        }

        private byte[] stageAndDiff(Path work, Path index) throws IOException, InterruptedException {
            invoke(work, index, List.of("add", "-A", "--", "."), 4096);
            return invoke(work, index, List.of("diff", "--cached", "--binary", "--full-index", "--no-ext-diff",
                "--no-textconv", base, "--", "."), PATCH_LIMIT);
        }

        private byte[] invoke(Path work, Path index, List<String> args, int limit) throws IOException, InterruptedException {
            var argv = new ArrayList<>(List.of("--git-dir=" + directory.resolve("git"), "--work-tree=" + work));
            argv.addAll(args);
            return RepositoryGit.run(work, index, argv, limit);
        }
    }

    /** Observe the exact revision between developer edits so a changed workspace cannot become the next patch. */
    static final class RevisionEdits implements AutoCloseable {
        private final Checkout checkout;
        private VerificationCopy reference;
        private byte[] expected;

        RevisionEdits(Checkout checkout, byte[] reviewed) {
            this.checkout = checkout;
            this.expected = reviewed;
        }

        void requireCurrent(byte[] captured) {
            if (!Arrays.equals(expected, captured)) {
                throw KernelProblem.conflict("workspace_changed", "Workspace changed outside the revision turn");
            }
        }

        String edit(Call call, Supplier<String> operation) {
            synchronized (checkout.lock()) {
                try {
                    requireCurrent(checkout.capturePatch());
                    if (reference == null) reference = checkout.verificationCopy(expected);
                    if (!(call.arguments().get("path") instanceof String path)
                            || !(call.arguments().get("before") instanceof String before)
                            || !(call.arguments().get("after") instanceof String after)) throw changed();
                    var target = checkedTarget(reference.copy(), path);
                    var prior = readText(checkedTarget(checkout.copy(), path));
                    // Git can clean CRLF (or other working-tree encodings) when capturing a patch.
                    // Bind the live file_read bytes to the reviewed Git artifact before using that preimage.
                    if (!java.util.Objects.equals(prior, readText(target))) {
                        if (prior == null) throw changed();
                        Files.writeString(target, prior);
                        requireCurrent(referencePatch());
                    }
                    var result = operation.get();
                    Files.writeString(target, replacement(prior == null ? "" : prior, before, after));
                    expected = referencePatch();
                    requireCurrent(checkout.capturePatch());
                    return result;
                } catch (KernelProblem problem) {
                    throw new ToolFailure(problem.code);
                } catch (IOException unavailable) {
                    throw new ToolFailure("workspace_unavailable");
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new ToolFailure("worker_interrupted");
                }
            }
        }

        private byte[] referencePatch() throws IOException, InterruptedException {
            return checkout.stageAndDiff(reference.copy(), reference.directory().resolve("index"));
        }

        private static Path checkedTarget(Path work, String path) throws IOException {
            Path root = work.toRealPath();
            Path relative = Path.of(path);
            if (path.isBlank() || relative.isAbsolute() || relative.startsWith("..")
                    || !relative.normalize().equals(relative)) throw changed();
            for (var part : relative) {
                if (".git".equalsIgnoreCase(part.toString())) throw changed();
            }
            Path target = root.resolve(relative);
            if (target.equals(root) || !target.getParent().toRealPath().equals(target.getParent())
                    || Files.isSymbolicLink(target)) throw changed();
            return target;
        }

        private static String readText(Path target) throws IOException {
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) return null;
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw changed();
            if (target.getFileSystem().supportedFileAttributeViews().contains("unix")
                    && !Integer.valueOf(1).equals(Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS))) throw changed();
            try (var source = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
                var bytes = source.readNBytes(WorkspaceTools.MAX_DOCUMENT_BYTES + 1);
                if (bytes.length > WorkspaceTools.MAX_DOCUMENT_BYTES) throw changed();
                return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            }
        }

        private static String replacement(String prior, String before, String after) {
            if (prior.equals(before)) return after;
            int at = prior.indexOf(before);
            if (before.isEmpty() || at < 0 || prior.indexOf(before, at + 1) >= 0) throw changed();
            return prior.substring(0, at) + after + prior.substring(at + before.length());
        }

        @Override public void close() throws IOException {
            if (reference != null) reference.close();
        }

        private static KernelProblem changed() {
            return KernelProblem.conflict("workspace_changed", "Edit does not match the reviewed workspace");
        }
    }

    public record VerificationCopy(Path directory) implements AutoCloseable {
        public Path copy() { return directory.resolve("work"); }

        @Override public void close() throws IOException {
            deleteTree(directory);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path child : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(child);
        }
    }

}
