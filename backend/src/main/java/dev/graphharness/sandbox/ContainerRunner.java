package dev.graphharness.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Executes a previously authorized command in a service-owned per-run copy. */
public final class ContainerRunner {
    public enum Shell {
        BASH("public.ecr.aws/docker/library/bash@sha256:7735d3c2e575aa30afc281d80934d6ad89e55920de2d70094c8a6d92197f11d4", List.of("/usr/local/bin/bash","--noprofile","--norc","-c")),
        SH("public.ecr.aws/docker/library/alpine@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f", List.of("/bin/sh", "-c")),
        POWERSHELL("mcr.microsoft.com/powershell@sha256:62300a213a9293916333df2b014cd3a8f22fb0b0b65f2bb446aaf436bcf8c868", List.of(
            "pwsh", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command"));

        private final String image;
        private final List<String> invocation;
        Shell(String image, List<String> invocation) {
            this.image = image;
            this.invocation = invocation;
        }
    }

    public record Result(int exitCode, boolean timedOut, String output, boolean truncated) {}
    private final Path copies;

    public ContainerRunner(Path copies) throws IOException {
        this.copies = copies.toRealPath();
    }

    public Result execute(Path copy, Shell shell, String command, Duration timeout)
            throws IOException, InterruptedException {
        return execute(copy,shell,command,timeout,".");
    }

    public Result execute(Path copy, Shell shell,String command,Duration timeout,String cwd)
            throws IOException,InterruptedException {
        return executeShell(copy, shell, command, timeout, cwd, false);
    }

    /** The owner check inspects exactly the captured patch. Scratch output belongs in /tmp. */
    public Result check(Path copy, String script) throws IOException, InterruptedException {
        return executeShell(copy, Shell.BASH, script, Duration.ofSeconds(30), ".", true);
    }

    private Result executeShell(Path copy, Shell shell, String command, Duration timeout, String cwd, boolean readOnly)
            throws IOException, InterruptedException {
        Path directory = copy.toRealPath();
        Path working = directory.resolve(cwd).toRealPath();
        if (!working.startsWith(directory) || !Files.isDirectory(working)) throw new IllegalArgumentException("Invalid sandbox cwd");
        String workdir = "/work/" + directory.relativize(working).toString().replace(java.io.File.separatorChar,'/');
        var arguments = new ArrayList<>(shell.invocation.subList(1, shell.invocation.size()));
        arguments.add(command);
        return execute(copy, shell.image, shell.invocation.getFirst(), arguments, timeout, readOnly, workdir);
    }

    Result execute(Path copy, String image, String executable, List<String> arguments, Duration timeout,
                   boolean readOnlyCopy) throws IOException, InterruptedException {
        return execute(copy,image,executable,arguments,timeout,readOnlyCopy,"/work");
    }

    private Result execute(Path copy,String image,String executable,List<String> arguments,Duration timeout,
                           boolean readOnlyCopy,String workdir) throws IOException,InterruptedException {
        Path directory = copy.toRealPath();
        if (!copies.equals(directory.getParent()) || !Files.isDirectory(directory)
                || directory.toString().contains(",") || directory.toString().contains("\"")) {
            throw new IllegalArgumentException("Expected a direct child of the run-copies directory");
        }
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofMinutes(15)) > 0) {
            throw new IllegalArgumentException("Timeout must be positive and at most 15 minutes");
        }
        String name = "graph-harness-" + UUID.randomUUID();
        var create = new ArrayList<>(List.of("docker", "create", "--pull=never", "--name", name,
            "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--pids-limit=64", "--memory=256m", "--cpus=1", "--user=" + sandboxUser(directory),
            "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=32m", "--env=HOME=/tmp", "--log-driver=none",
            "--mount", "type=bind,src=" + directory + ",dst=/work,bind-recursive=disabled" + (readOnlyCopy ? ",readonly" : ""), "--workdir="+workdir,
            "--entrypoint", executable, image));
        create.addAll(arguments);
        try (var container = new ContainerLease(name)) {
            Result created = invoke(create, Duration.ofSeconds(30));
            if (created.exitCode() != 0) throw new IOException("Container creation failed: " + created.output());
            return invoke(List.of("docker", "start", "--attach", name), timeout);
        }
    }

    private record ContainerLease(String name) implements AutoCloseable {
        @Override public void close() throws IOException, InterruptedException {
            Result cleanup = invoke(List.of("docker", "rm", "--force", name), Duration.ofSeconds(20));
            if (cleanup.exitCode() != 0 && !cleanup.output().contains("No such container")) {
                throw new IOException("Could not confirm removal of " + name + ": " + cleanup.output());
            }
        }
    }

    // A non-root owner can edit its private checkout without making it world-writable.
    private static String sandboxUser(Path directory) throws IOException {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            int uid = (int) Files.getAttribute(directory, "unix:uid");
            int gid = (int) Files.getAttribute(directory, "unix:gid");
            if (uid > 0 && gid > 0) return uid + ":" + gid;
        }
        return "65534:65534";
    }

    private static Result invoke(List<String> argv, Duration deadline) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        var buffer = new ByteArrayOutputStream();
        boolean[] truncated = {false};
        IOException[] failure = {null};
        var reader = Thread.ofVirtual().start(() -> {
            try (var stream = process.getInputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = stream.read(chunk)) != -1;) {
                    int keep = Math.min(n, 65536 - buffer.size());
                    buffer.write(chunk, 0, keep);
                    if (keep < n) truncated[0] = true;
                }
            } catch (IOException e) {
                failure[0] = e;
            }
        });
        try {
            boolean finished = process.waitFor(deadline.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished && !process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)) {
                throw new IOException("Docker client did not stop after the deadline");
            }
            if (!reader.join(Duration.ofSeconds(2))) {
                throw new IOException("Docker client output did not close");
            }
            if (finished && failure[0] != null) throw failure[0];
            return new Result(finished ? process.exitValue() : -1, !finished,
                buffer.toString(StandardCharsets.UTF_8), truncated[0]);
        } finally {
            process.destroyForcibly();
        }
    }
}
