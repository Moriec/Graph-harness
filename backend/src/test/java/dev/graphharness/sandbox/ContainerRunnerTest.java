package dev.graphharness.sandbox;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class ContainerRunnerTest {
    @TempDir Path temp;

    @Test void refusesDirectoriesOutsideRegisteredCopies() throws Exception {
        Path root = Files.createDirectory(temp.resolve("copies"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), outside);
        var runner = new ContainerRunner(root);
        for (Path invalid : new Path[]{root, outside, alias}) {
            assertThrows(IllegalArgumentException.class, () -> runner.execute(
                invalid, ContainerRunner.Shell.SH, "true", Duration.ofSeconds(2)));
        }
    }

    @Test @EnabledIfEnvironmentVariable(named="HARNESS_DOCKER_TEST", matches="1")
    void isolatesHostAndKillsTimedOutContainer() throws Exception {
        Path root = Files.createDirectory(temp.resolve("copies"));
        Path copy = Files.createDirectory(root.resolve("run-1"));
        if (copy.getFileSystem().supportedFileAttributeViews().contains("unix")
                && (int) Files.getAttribute(copy, "unix:uid") == 0) {
            Files.setAttribute(copy, "unix:uid", 65534);
        }
        Path marker = Files.writeString(temp.resolve("private-marker"), "host-only");
        var runner = new ContainerRunner(root);
        var result = runner.execute(copy, ContainerRunner.Shell.SH,
            "test ! -e '" + marker + "' && test ! -w /etc && pwd && echo ok > result",
            Duration.ofSeconds(8));
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("/work", result.output().trim());
        assertEquals("ok", Files.readString(copy.resolve("result")).trim());
        var failed = runner.execute(copy, ContainerRunner.Shell.SH,
            "yes a | head -c 70000; exit 19", Duration.ofSeconds(8));
        assertEquals(19, failed.exitCode());
        assertTrue(failed.truncated());
        assertEquals(65536, failed.output().length());
        var timeout = runner.execute(copy, ContainerRunner.Shell.SH,
            "sleep 4 && touch escaped", Duration.ofSeconds(1));
        assertTrue(timeout.timedOut());
        Thread.sleep(4100);
        assertFalse(Files.exists(copy.resolve("escaped")));
    }
    @Test @EnabledIfEnvironmentVariable(named="HARNESS_DOCKER_TEST", matches="1")
    void interruptionRemovesRunningContainer() throws Exception {
        Path root = Files.createDirectory(temp.resolve("copies"));
        Path copy = Files.createDirectory(root.resolve("cancel"));
        if (copy.getFileSystem().supportedFileAttributeViews().contains("unix")
                && (int) Files.getAttribute(copy, "unix:uid") == 0) {
            Files.setAttribute(copy, "unix:uid", 65534);
        }
        var runner = new ContainerRunner(root);
        var outcome = new java.util.concurrent.atomic.AtomicReference<Exception>();
        Thread task = Thread.ofVirtual().start(() -> {
            try {
                runner.execute(copy, ContainerRunner.Shell.SH,
                    "touch started; sleep 4; touch finished", Duration.ofSeconds(10));
            } catch (Exception e) {
                outcome.set(e);
            }
        });
        try {
            long until = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (!Files.exists(copy.resolve("started")) && System.nanoTime() < until) {
                Thread.sleep(25);
            }
            assertTrue(Files.exists(copy.resolve("started")));
        } finally {
            task.interrupt();
            assertTrue(task.join(Duration.ofSeconds(25)));
        }
        assertInstanceOf(InterruptedException.class, outcome.get());
        assertEquals(0, outcome.get().getSuppressed().length);
        Thread.sleep(4100);
        assertFalse(Files.exists(copy.resolve("finished")));
    }

    @Test @EnabledIfEnvironmentVariable(named="HARNESS_PWSH_TEST", matches="1")
    void executesPowerShellInLinuxContainer() throws Exception {
        Path root = Files.createDirectory(temp.resolve("copies"));
        Path copy = Files.createDirectory(root.resolve("run-ps"));
        var result = new ContainerRunner(root).execute(copy, ContainerRunner.Shell.POWERSHELL,
                "$PSVersionTable.PSVersion.Major; $IsLinux", Duration.ofSeconds(30));
        assertEquals(0, result.exitCode(), result.output());
        assertEquals("7\nTrue", result.output().strip().replace("\r\n", "\n"));
    }
}
