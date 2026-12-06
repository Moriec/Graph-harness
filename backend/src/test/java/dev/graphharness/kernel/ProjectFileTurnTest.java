package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;
import static dev.graphharness.turn.TurnLoop.*;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named="HARNESS_FILES_TEST",matches="1")
class ProjectFileTurnTest {
    @TempDir Path temp;

    @ParameterizedTest
    @CsvSource({"false,completed", "true,tool_error"})
    void createsFirstFileOnlyWhileTheReadPathIsMissing(boolean emptyFileAppears, String state) throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        git(repo, "init", "-b", "main");
        git(repo, "-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid",
            "commit", "--allow-empty", "-m", "empty");
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openProject(repo.toString());
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id", "a").put("name", "Test");
        agent.putObject("route").put("connectionId", "fixture").put("model", "demo");
        agent.putArray("permissions").add("file_tree").add("file_read").add("file_edit");
        store.saveGraph(project.id(), new KernelModels.SaveGraph("config", 0L, "a", List.of(agent), List.of()));
        var run = store.startRun(project.id(), new KernelModels.StartRun("run", "create README", List.of(), null));
        var manager = new RunWorkspace(temp.resolve("data"));
        Path target = manager.prepare(project, run).copy().resolve("README.md");
        var step = new AtomicInteger();
        Gateway gateway = request -> {
            Message answer = switch (step.getAndIncrement()) {
                case 0 -> Message.assistant("", List.of(new Call("list", "file_tree", Map.of("path", "."))), null);
                case 1 -> {
                    assertEquals("[]", request.messages().getLast().content());
                    yield Message.assistant("", List.of(new Call("dir", "file_read", Map.of("path", "."))), null);
                }
                case 2 -> {
                    var directory = json.readTree(request.messages().getLast().content());
                    assertEquals("directory", directory.path("kind").asString());
                    assertFalse(directory.has("contextId"));
                    yield Message.assistant("", List.of(new Call("file", "file_read", Map.of("path", "README.md"))), null);
                }
                case 3 -> {
                    var missing = json.readTree(request.messages().getLast().content());
                    assertEquals("missing", missing.path("kind").asString());
                    if (emptyFileAppears) assertDoesNotThrow(() -> Files.createFile(target));
                    yield Message.assistant("", List.of(new Call("create", "file_edit", Map.of("path", "README.md",
                        "before", "", "after", "# Hello\n", "contextId", missing.path("contextId").asString()))), null);
                }
                default -> Message.assistant("Done", List.of(), null);
            };
            return new Reply(request.requestId(), answer, Telemetry.unknown());
        };
        var turns = new SessionTurns(store, gateway, List.of(new ProjectFileTools(manager, store)));
        assertEquals(state, turns.execute(project.id(), run.entrySessionId(), new SessionTurns.Input("cmd", "create")).state());
        assertEquals(emptyFileAppears ? "" : "# Hello\n", Files.readString(target));
        assertFalse(Files.exists(repo.resolve("README.md")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "whole file, 'header old footer', 'header old footer', 'new', 'new', completed",
        "unique fragment, 'header old footer', 'old', 'new', 'header new footer', completed",
        "repeated fragment, 'header old old footer', 'old', 'new', 'header old old footer', tool_error",
        "overlapping matches, 'header aaa footer', 'aa', 'new', 'header aaa footer', tool_error",
        "missing fragment, 'header old footer', 'absent', 'new', 'header old footer', tool_error"
    })
    void dispatchesFileReadAndBoundEditOnTheRunCopy(String description, String source, String before,
                                                   String after, String expected, String state) throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        git(repo,"init","-b","main");
        Files.createDirectory(repo.resolve("src"));
        Files.writeString(repo.resolve("src/AGENTS.md"),"Change only the form");
        Files.writeString(repo.resolve("src/form"),source);
        git(repo,"add",".");
        git(repo,"-c","user.name=fixture","-c","user.email=fixture@example.invalid","commit","-m","fixture");
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openProject(repo.toString());
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id","a").put("name","Test");
        agent.putObject("route").put("connectionId","fixture").put("model","demo");
        agent.putArray("permissions").add("file_read").add("file_edit");
        store.saveGraph(project.id(),new KernelModels.SaveGraph("config",0L,"a",List.of(agent), List.of()));
        var run = store.startRun(project.id(),new KernelModels.StartRun("run","update",List.of(),null));
        var manager = new RunWorkspace(temp.resolve("data"));
        var step = new AtomicInteger();
        Gateway gateway = request -> {
            Message answer = switch(step.getAndIncrement()) {
                case 0 -> Message.assistant("",List.of(new Call("read","file_read",Map.of("path","src/form"))),null);
                case 1 -> {
                    var value = json.readTree(request.messages().getLast().content());
                    assertEquals("Change only the form",value.path("instructions").get(0).path("text").asString());
                    yield Message.assistant("",List.of(new Call("edit","file_edit",Map.of("path","src/form",
                        "before",before,"after",after,"contextId",value.path("contextId").asString()))),null);
                }
                default -> Message.assistant("Changed",List.of(),null);
            };
            return new Reply(request.requestId(),answer,Telemetry.unknown());
        };
        var turns = new SessionTurns(store,gateway,List.of(new ProjectFileTools(manager, store)));
        assertEquals(state,turns.execute(project.id(),run.entrySessionId(),new SessionTurns.Input("cmd","edit")).state());
        assertEquals(source,Files.readString(repo.resolve("src/form")));
        assertEquals(expected,Files.readString(manager.prepare(project,run).copy().resolve("src/form")));
    }

    private static void git(Path repo,String... args) throws Exception {
        var cmd = new java.util.ArrayList<>(List.of("git","-C",repo.toString()));
        cmd.addAll(List.of(args));
        var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0,process.waitFor(),output);
    }
}
