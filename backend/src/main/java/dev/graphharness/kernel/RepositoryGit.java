package dev.graphharness.kernel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class RepositoryGit {
    private RepositoryGit() {}

    static Process start(Path cwd, Path index, List<String> args) throws IOException {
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
        return pb.start();
    }

    static byte[] run(Path cwd, Path index, List<String> args, int limit) throws IOException, InterruptedException {
        var process = start(cwd, index, args);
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
            if (process.exitValue() != 0) throw new IOException("Git operation failed");
            return output.toByteArray();
        } finally {
            process.destroyForcibly();
        }
    }
}
