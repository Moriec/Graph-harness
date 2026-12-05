package dev.graphharness.kernel;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class GitPatchApplication {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int OUTPUT_LIMIT = 1024 * 1024;
    private static final Object[] PROJECT_LOCKS = java.util.stream.IntStream.range(0, 32).mapToObj(index -> new Object()).toArray();

    private GitPatchApplication() {}

    static Result apply(String directory, AcceptanceModels.Patch patch) {
        synchronized (PROJECT_LOCKS[Math.floorMod(directory.hashCode(), PROJECT_LOCKS.length)]) {
            boolean writing = false;
            Path input = null;
            try {
                Path repository = Path.of(directory);
                if (!KernelGit.repository(directory).equals(directory)) {
                    return conflict("Project worktree has changed");
                }
                input = Files.createTempFile("graph-accepted-", ".diff");
                byte[] bytes = patch.diffBase64() == null ? patch.diff().getBytes(UTF_8)
                    : AcceptanceStore.patchBytes(null, patch.diffBase64());
                Files.write(input, bytes);
                var paths = affectedPaths(repository, input);
                sameBranchAndBase(repository, patch);
                verifyUnchanged(repository, patch.base(), paths);
                if (git(repository, "apply", "--check", "--whitespace=nowarn", "--", input.toString()).exitCode() != 0) {
                    return conflict("Patch does not fit the working tree");
                }
                sameBranchAndBase(repository, patch);
                verifyUnchanged(repository, patch.base(), paths);
                writing = true;
                var applied = git(repository, "apply", "--whitespace=nowarn", "--", input.toString());
                return applied.exitCode() == 0 ? new Result("applied", "Accepted patch applied")
                    : new Result("unknown", "Git did not confirm the application result");
            } catch (Conflict conflict) {
                return conflict(conflict.getMessage());
            } catch (IOException | KernelProblem failure) {
                return writing ? new Result("unknown", "Git did not confirm the application result")
                    : conflict("Git could not verify the patch and working tree");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return writing ? new Result("unknown", "Application interrupted before Git confirmed the result")
                    : conflict("Git verification was interrupted");
            } finally {
                if (input != null) {
                    try {
                        Files.deleteIfExists(input);
                    } catch (IOException ignored) {
                        input.toFile().deleteOnExit();
                    }
                }
            }
        }
    }

    private static List<String> affectedPaths(Path directory, Path input) throws IOException, InterruptedException, Conflict {
        var changed = new LinkedHashSet<String>();
        var forward = git(directory, "apply", "--numstat", "-z", "--", input.toString());
        var reverse = git(directory, "apply", "--reverse", "--numstat", "-z", "--", input.toString());
        if (forward.exitCode() != 0 || reverse.exitCode() != 0) {
            throw new Conflict("Stored diff is invalid");
        }
        for (var output : List.of(forward, reverse)) {
            var decoder = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
            String records = decoder.decode(ByteBuffer.wrap(output.bytes())).toString();
            for (String line : records.split("\u0000")) {
                var fields = line.split("\t", 3);
                if (fields.length != 3 || fields[2].isEmpty()) {
                    throw new Conflict("Stored diff contains an unsupported file path");
                }
                changed.add(fields[2]);
            }
        }
        if (changed.size() > 2000) {
            throw new Conflict("Patch changes too many files");
        }
        return List.copyOf(changed);
    }

    private static void sameBranchAndBase(Path directory, AcceptanceModels.Patch patch)
            throws IOException, InterruptedException, Conflict {
        var branch = git(directory, "symbolic-ref", "--quiet", "HEAD");
        if (branch.exitCode() > 1) {
            throw new Conflict("Git could not verify the branch");
        }
        String current = branch.exitCode() == 0 ? new String(branch.bytes(), UTF_8).strip() : "HEAD";
        if (!current.equals(patch.branch())) {
            throw new Conflict("Git branch has changed");
        }
        if (!KernelGit.base(directory.toString(), null).equals(patch.base())) {
            throw new Conflict("Git base has changed");
        }
    }

    private static void verifyUnchanged(Path directory, String base, List<String> paths)
            throws IOException, InterruptedException, Conflict {
        var batch = new ArrayList<String>();
        int size = 0;
        for (String path : paths) {
            if (size + path.length() > 7000 && !batch.isEmpty()) {
                verifyBatch(directory, base, batch);
                batch.clear();
                size = 0;
            }
            batch.add(path);
            size += path.length() + 4;
        }
        verifyBatch(directory, base, batch);
    }

    private static void verifyBatch(Path directory, String base, List<String> paths)
            throws IOException, InterruptedException, Conflict {
        var working = new ArrayList<>(List.of("diff", "--no-ext-diff", "--no-textconv", "--quiet",
            "--ignore-submodules=none", base, "--"));
        var index = new ArrayList<>(working);
        index.add(1, "--cached");
        working.addAll(paths);
        index.addAll(paths);
        if (git(directory, working.toArray(String[]::new)).exitCode() != 0
                || git(directory, index.toArray(String[]::new)).exitCode() != 0) {
            throw new Conflict("A touched file has changed in the working tree or index");
        }
    }

    private static GitResult git(Path directory, String... args) throws IOException, InterruptedException {
        String nullFile = System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null";
        var command = new ArrayList<>(List.of("git", "--no-optional-locks", "--literal-pathspecs", "-C", directory.toString(),
            "-c", "core.fsmonitor=false", "-c", "core.hooksPath=" + nullFile));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.toUpperCase(Locale.ROOT).startsWith("GIT_"));
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", nullFile);
        env.put("GIT_TERMINAL_PROMPT", "0");

        var process = builder.start();
        var output = new ByteArrayOutputStream();
        var failure = new AtomicReference<IOException>();
        var reader = Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) {
                byte[] buffer = new byte[8192];
                for (int length; (length = stream.read(buffer)) != -1;) {
                    if (output.size() + length > OUTPUT_LIMIT) {
                        throw new IOException("Git output exceeds limit");
                    }
                    output.write(buffer, 0, length);
                }
            } catch (IOException error) {
                failure.set(error);
                process.destroyForcibly();
            }
        });
        try {
            if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS) || !reader.join(Duration.ofSeconds(2))) {
                throw new IOException("Git operation timed out");
            }
            if (failure.get() != null) {
                throw failure.get();
            }
            return new GitResult(process.exitValue(), output.toByteArray());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static Result conflict(String message) {
        return new Result("conflict", message);
    }

    record Result(String state, String message) {}
    private record GitResult(int exitCode, byte[] bytes) {}

    private static final class Conflict extends Exception {
        private Conflict(String message) {
            super(message);
        }
    }
}
