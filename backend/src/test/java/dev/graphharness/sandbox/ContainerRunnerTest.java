package dev.graphharness.sandbox;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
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
        assignWritableTestCopyOwner(copy);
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
        assignWritableTestCopyOwner(copy);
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
        assignWritableTestCopyOwner(copy);
        Files.writeString(copy.resolve("input.txt"), "inside");
        Path marker = Files.writeString(temp.resolve("outside-pwsh.txt"), "host-only");
        var runner = new ContainerRunner(root);
        var result = runner.execute(copy, ContainerRunner.Shell.POWERSHELL, """
            $ErrorActionPreference = 'Stop'
            if ($PSVersionTable.PSVersion.Major -lt 7 -or -not $IsLinux) { exit 21 }
            if ((Get-Location).Path -ne '/work') { exit 22 }
            if ((Get-Content -LiteralPath '/work/input.txt' -Raw) -ne 'inside') { exit 23 }
            if (Test-Path -LiteralPath '../outside-pwsh.txt') { exit 24 }
            Set-Content -LiteralPath '/work/result.txt' -Value 'ok' -NoNewline
            Write-Output ("PowerShell={0} Linux={1} Workdir={2}" -f $PSVersionTable.PSVersion, $IsLinux, (Get-Location).Path)
            """, Duration.ofSeconds(30));
        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.timedOut());
        assertTrue(result.output().contains("Linux=True Workdir=/work"), result.output());
        assertEquals("ok", Files.readString(copy.resolve("result.txt")));
        assertEquals("host-only", Files.readString(marker));

        var timeout = runner.execute(copy, ContainerRunner.Shell.POWERSHELL,
            "Start-Sleep -Seconds 5; Set-Content -LiteralPath '/work/escaped.txt' -Value 'unexpected'",
            Duration.ofSeconds(2));
        assertTrue(timeout.timedOut());
        assertEquals(-1, timeout.exitCode());
        Thread.sleep(5100);
        assertFalse(Files.exists(copy.resolve("escaped.txt")));
        System.out.println("Java host=" + System.getProperty("os.name") + " " + result.output().strip()
            + " BindMount=read-write OutsideMarker=hidden Timeout=confirmed");
    }

    private static void assignWritableTestCopyOwner(Path copy) throws IOException {
        if (copy.getFileSystem().supportedFileAttributeViews().contains("unix")
                && (int) Files.getAttribute(copy, "unix:uid") == 0) {
            Files.setAttribute(copy, "unix:uid", 65534);
        }
    }
}
