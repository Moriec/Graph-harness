package dev.graphharness.kernel;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

final class KernelGit {
    private static final Pattern COMMIT = Pattern.compile("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}");

    private KernelGit() {}

    static String repository(String directory) {
        Path path;
        try {
            path = Path.of(directory).toRealPath();
        } catch (IOException | InvalidPathException exception) {
            throw KernelProblem.invalid("Project directory is unavailable");
        }
        if (!Files.isDirectory(path)) {
            throw KernelProblem.invalid("Project directory is unavailable");
        }
        String root = query(path, "Project directory is not a Git worktree", "--show-toplevel");
        try {
            return Path.of(root).toRealPath().toString();
        } catch (IOException | InvalidPathException exception) {
            throw KernelProblem.invalid("Git worktree is unavailable");
        }
    }

    static String base(String directory, String base) {
        if (directory == null) {
            if (base != null) {
                throw KernelProblem.invalid("A personal run cannot have a Git base");
            }
            return null;
        }
        if (base != null && !COMMIT.matcher(base).matches()) {
            throw KernelProblem.invalid("Git base must be a full commit ID");
        }
        String revision = base == null ? "HEAD" : base;
        String commit = query(Path.of(directory), "Git base is not a commit in the project",
            "--verify", revision + "^{commit}");
        if (base != null && !base.equalsIgnoreCase(commit)) {
            throw KernelProblem.invalid("Git base must identify a commit");
        }
        return commit;
    }

    private static String query(Path path, String failure, String... args) {
        var arguments = new java.util.ArrayList<>(java.util.List.of("rev-parse"));
        arguments.addAll(java.util.List.of(args));
        return command(path, failure, arguments.toArray(String[]::new));
    }

    static String command(Path path, String failure, String... args) {
        var command = new java.util.ArrayList<>(java.util.List.of("git", "--no-optional-locks", "-C", path.toString()));
        command.addAll(java.util.List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        Process process;
        try {
            process = builder.start();
        } catch (IOException exception) {
            throw gitUnavailable(exception);
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw gitUnavailable(null);
            }
            if (process.exitValue() != 0) {
                throw KernelProblem.invalid(failure);
            }
            try (var output = process.getInputStream()) {
                return new String(output.readAllBytes(), UTF_8).replaceFirst("\\r?\\n$", "");
            }
        } catch (IOException exception) {
            throw gitUnavailable(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw gitUnavailable(exception);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static KernelProblem gitUnavailable(Throwable cause) {
        return new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "git_unavailable", "Git is unavailable", cause);
    }
}
