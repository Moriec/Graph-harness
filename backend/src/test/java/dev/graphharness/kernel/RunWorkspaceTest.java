package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunWorkspaceTest {
    @TempDir Path temp;

    @Test void capturesBinaryAndNewFilesWithoutChangingOwnerCheckoutOrIndex() throws Exception {
        var repo = Files.createDirectory(temp.resolve("repo"));
        git(repo,"init","-b","main");
        Files.writeString(repo.resolve("tracked"),"before");
        git(repo,"add","tracked");
        git(repo,"-c","user.name=fixture","-c","user.email=fixture@example.invalid","commit","-m","fixture");
        String base = git(repo,"rev-parse","HEAD").strip();
        var project = new KernelModels.Project(UUID.randomUUID().toString(),"repository",repo.toString(),null);
        var run = new KernelModels.Run(UUID.randomUUID().toString(),"goal",List.of(),base,1,"a","s");
        var manager = new RunWorkspace(temp.resolve("data"));
        var workspace = manager.prepare(project,run);
        assertEquals("refs/heads/main",workspace.branch());
        assertFalse(Files.exists(workspace.copy().resolve(".git")));
        Files.writeString(workspace.copy().resolve("tracked"),"after");
        Files.write(workspace.copy().resolve("new.bin"),new byte[]{0, 1, 2, 0, -1});
        var reopened = manager.prepare(project,run);
        var patch = new String(reopened.capturePatch(),StandardCharsets.UTF_8);
        assertTrue(patch.contains("+after"));
        assertTrue(patch.contains("GIT binary patch"));
        assertEquals("",git(repo,"status","--porcelain"));
        assertEquals("before", Files.readString(repo.resolve("tracked")));
    }

    private static String git(Path root,String... args) throws Exception {
        var cmd = new java.util.ArrayList<>(List.of("git","-C",root.toString()));
        cmd.addAll(List.of(args));
        var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        assertEquals(0,process.waitFor(),output);
        return output;
    }
}
