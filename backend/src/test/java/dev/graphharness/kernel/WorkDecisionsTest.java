package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkDecisionsTest {
    @TempDir Path temp;

    @Test void pendingOwnerCommandSurvivesAHundredLaterCompletedCommands() throws Exception {
        var kernel = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = kernel.openPersonal().id();
        var otherRepo = Files.createDirectory(temp.resolve("other"));
        assertEquals(0, new ProcessBuilder("git", "init", "-q", otherRepo.toString()).start().waitFor());
        var other = kernel.openProject(otherRepo.toString()).id();
        var gate = new CommandGate(kernel, (scope, op, check) -> "", (context, policy, op) -> null);
        gate.currentPolicy(project);
        kernel.database().write(c -> {
            for (int i = 0; i <= 105; i++) {
                var id = "record-" + i;
                execute(c, "INSERT INTO command_reviews VALUES (?,?,?,?,?,?)", project, id, "session", id, "worker",
                    "{\"state\":\"" + (i == 0 ? "owner" : "done") + "\",\"scope\":{\"agentId\":\"agent\",\"runId\":\"run\",\"sessionId\":\"session\"},\"operation\":{\"script\":\"git status\"}}");
            }
            return null;
        });
        assertEquals(List.of("record-0"), gate.pendingOwnerCommands(project).stream().map(CommandGate.PendingCommand::id).toList());
        assertTrue(gate.pendingOwnerCommands(other).isEmpty());
        assertThrows(KernelProblem.class, () -> gate.forOwner(other, "record-0"));
        assertEquals("git status", gate.pendingOwnerCommands(project).getFirst().scriptPreview());
    }
}
