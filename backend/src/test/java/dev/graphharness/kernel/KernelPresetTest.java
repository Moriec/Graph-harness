package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class KernelPresetTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path temp;
    private Path data;
    private KernelStore store;

    @BeforeEach
    void openStore() {
        data = temp.resolve("kernel.sqlite");
        store = new KernelStore(data);
    }

    @Test
    void allDistributedRolesExposeTheirWorkingPermissionsInBothLibraries() {
        var templates = store.agentTemplates();
        int members = 0;
        for (String id : List.of("specialists", "artel", "quick-fix", "diagnosis", "documentation")) {
            for (var role : store.getPreset(id, null).configuration().agents()) {
                members++;
                var source = role.sourceTemplate();
                var template = templates.stream().filter(t -> t.id().equals(source.templateId())).findFirst().orElseThrow();
                assertThat(template.version()).isEqualTo(source.version());
                var permissions = role.permissions();
                assertThat(template.configuration().permissions()).isEqualTo(permissions);
                assertThat(permissions).as("%s/%s", id, role.id()).contains("read_goal", "list_peers", "tasks");
                boolean reads = !role.id().equals("dispatcher");
                boolean writes = id.equals("artel") || role.id().equals("developer") || role.id().equals("writer");
                assertThat(permissions.contains("file_tree")).isEqualTo(reads);
                assertThat(permissions.contains("file_read")).isEqualTo(reads);
                assertThat(permissions.contains("file_edit")).isEqualTo(writes);
                assertThat(permissions.contains("run_command")).isEqualTo(id.equals("artel"));
            }
        }
        assertThat(members).isEqualTo(13);
    }

    @Test
    void appliedSpecialistTeamCanHandOffWorkWithItsDefaultFilePermissions() throws Exception {
        var repo = project("specialists");
        var accessibleStore = new KernelStore(data, (project, reference) -> reference.type().equals("connection"));
        new KernelBoard(accessibleStore).initialize();
        var route = new PresetModels.Route("connection", "model", "medium");
        for (var member : accessibleStore.getPreset("specialists", null).configuration().agents()) {
            var source = member.sourceTemplate();
            accessibleStore.editAgentTemplate(source.templateId(), new AgentTemplateLibrary.Edit(source.version(),
                member.copy(null, route, null)));
        }
        var preset = accessibleStore.getPreset("specialists", null);
        var graph = accessibleStore.applyPreset(repo.id(), new PresetModels.Apply("apply-defaults",
            new PresetModels.Selection(preset.id(), preset.version()), 0L, true));
        var candidates = accessibleStore.database().read(db ->
            GraphDelegationPlan.candidates(db, accessibleStore, repo, graph, graph.entryAgentId()));
        assertThat(candidates).anyMatch(pair -> pair.developerId().equals("developer") && pair.testerId().equals("tester"));
    }

    @Test
    void upgradingV8ChangesDefaultsOnceAndRespectsOwnerEdits() throws Exception {
        var old = temp.resolve("v8.sqlite");
        PresetModels.Preset pinned;
        AgentTemplateLibrary.Template custom;
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + old);
             var sql = db.createStatement()) {
            for (int version = 1; version <= 8; version++) {
                try (var schema = getClass().getResourceAsStream("/kernel/schema-v" + version + ".sql")) {
                    for (String statement : new String(schema.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                        if (!statement.isBlank()) sql.execute(statement);
                    }
                }
            }
            PresetLibrary.seed(db);
            PresetLibrary.installPracticalTeams(db);
            BuiltinAgentTemplates.install(db);
            pinned = PresetLibrary.get(db, "specialists", null);
            var team = pinned.configuration().agents();
            for (var member : team) {
                if (!List.of("developer", "designer").contains(member.id())) continue;
                var source = member.sourceTemplate();
                var permissions = member.id().equals("designer") ? List.of("review") : member.permissions();
                var edited = new PresetModels.Agent(null, member.name(), "custom", member.instructions(),
                    new PresetModels.Route("chosen", "chosen-model", "high"), List.of(), List.of(), permissions,
                    List.of("src"), 2);
                AgentTemplateLibrary.edit(db, source.templateId(), new AgentTemplateLibrary.Edit(source.version(), edited));
            }
            var quickDeveloper = PresetLibrary.get(db, "quick-fix", null).configuration().agents().getFirst();
            var legacyPermissions = new ArrayList<>(quickDeveloper.permissions());
            legacyPermissions.add("tasks");
            var duplicate = new PresetModels.Agent(null, quickDeveloper.name(), null, quickDeveloper.instructions(),
                null, List.of(), List.of(), legacyPermissions, quickDeveloper.fileRoots(), 1);
            var quickSource = quickDeveloper.sourceTemplate();
            AgentTemplateLibrary.edit(db, quickSource.templateId(), new AgentTemplateLibrary.Edit(quickSource.version(), duplicate));
            custom = AgentTemplateLibrary.create(db, team.getFirst());
            sql.execute("PRAGMA user_version=8");
        }

        var upgraded = new KernelStore(old);
        var latest = upgraded.getPreset("specialists", null);
        assertThat(latest.version()).isGreaterThan(pinned.version());
        assertThat(upgraded.getPreset("specialists", pinned.version())).isEqualTo(pinned);
        assertThat(upgraded.agentTemplates()).contains(custom);
        var developer = latest.configuration().agents().stream().filter(a -> a.id().equals("developer")).findFirst().orElseThrow();
        assertThat(developer.permissions()).contains("file_read", "file_edit");
        assertThat(developer.fileRoots()).containsExactly("src");
        assertThat(developer.route()).isEqualTo(new PresetModels.Route("chosen", "chosen-model", "high"));
        var designer = latest.configuration().agents().stream().filter(a -> a.id().equals("designer")).findFirst().orElseThrow();
        assertThat(designer.permissions()).containsExactly("review");
        assertThat(upgraded.getPreset("quick-fix", null).configuration().agents().getFirst().permissions())
            .contains("read_goal").doesNotHaveDuplicates();
        boolean pendingRoutes = upgraded.database().read(BuiltinAgentTemplates::hasUnconfiguredSeeds);
        assertThat(pendingRoutes).isTrue();
        assertThat(new KernelStore(old).getPreset("specialists", null)).isEqualTo(latest);
    }

    @Test
    void builtinAndCustomPresetsKeepIdsNamesAndVersionHistoryAcrossRestart() {
        var artel = store.getPreset("artel", 1L);
        assertThat(artel.name()).isEqualTo("Артель");
        assertThat(artel.configuration().agents()).hasSize(2);
        assertThat(artel.configuration().agents().getFirst().taskLimit()).isEqualTo(1);
        assertThat(artel.configuration().links().getFirst().permissions()).containsExactly("question", "handoff", "task");
        var specialists = store.getPreset("specialists", 1L);
        assertThat(specialists.name()).isEqualTo("Команда специалистов");
        assertThat(specialists.configuration().entryAgentId()).isEqualTo("dispatcher");

        var first = store.createPreset(new PresetModels.Create("Моя команда", new PresetModels.Selection(artel.id(), 1L), null, null));
        var second = store.createPreset(new PresetModels.Create("Моя команда", null, null, null));
        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(first.configuration()).isEqualTo(artel.configuration());
        assertThat(second.configuration().agents()).isEmpty();

        store.renamePreset(artel.id(), "Коллеги");
        store.renamePreset(first.id(), "Соседи");
        var revised = store.savePresetConfiguration(first.id(), new PresetModels.SaveVersion(1L,
            new PresetModels.Configuration(null, List.of(), List.of(), null)));
        assertThat(revised.version()).isEqualTo(2);
        assertThatThrownBy(() -> store.savePresetConfiguration(first.id(),
            new PresetModels.SaveVersion(1L, artel.configuration()))).isInstanceOf(KernelProblem.class);

        var reopened = new KernelStore(data);
        assertThat(reopened.getPreset(artel.id(), 1L).name()).isEqualTo("Коллеги");
        assertThat(reopened.getPreset(first.id(), 1L).name()).isEqualTo("Соседи");
        assertThat(reopened.getPreset(first.id(), 1L).configuration()).isEqualTo(artel.configuration());
        assertThat(reopened.getPreset(first.id(), 2L)).isEqualTo(revised);
        assertThat(reopened.getPreset(second.id(), 1L)).isEqualTo(second);
    }

    @Test
    void applyRequiresPreviewOfTheCurrentRevisionAndKeepsProjectsIndependent() throws Exception {
        var first = project("first");
        var second = project("second");
        var team = store.createPreset(new PresetModels.Create("Одна команда",
            new PresetModels.Selection("artel", 1L), null, null));
        var selection = new PresetModels.Selection(team.id(), 1L);

        var preview = store.previewPreset(first.id(), selection);
        assertThat(preview.before().agents()).isEmpty();
        assertThat(preview.after().agents()).hasSize(2);
        assertThat(store.snapshot(first.id()).graph()).isEqualTo(preview.before());
        assertThatThrownBy(() -> store.applyPreset(first.id(),
            new PresetModels.Apply("reject", selection, 0L, false))).isInstanceOf(KernelProblem.class);
        var firstApply = new PresetModels.Apply("apply", selection, 0L, true);
        var applied = store.applyPreset(first.id(), firstApply);
        assertThat(applied).isEqualTo(preview.after());
        assertThat(store.applyPreset(first.id(), firstApply)).isEqualTo(applied);
        assertThatThrownBy(() -> store.applyPreset(first.id(),
            new PresetModels.Apply("stale", selection, 0L, true))).isInstanceOf(KernelProblem.class);
        store.applyPreset(second.id(), new PresetModels.Apply("apply", selection, 0L, true));
        var edited = store.saveGraph(first.id(), new KernelModels.SaveGraph("edit", 1L, "entry",
            List.of(JSON.createObjectNode().put("id", "entry").put("name", "My agent")), List.of()));
        assertThat(edited.sourcePreset()).isEqualTo(selection);
        assertThat(edited.rules()).isEqualTo(applied.rules());
        var afterEdit = store.startRun(first.id(), new KernelModels.StartRun("edited-run", "Goal", List.of(), null));
        assertThat(afterEdit.presetAtStart().selection()).isEqualTo(selection);
        assertThat(afterEdit.presetAtStart().name()).isEqualTo("Одна команда");
        var saved = store.createPreset(new PresetModels.Create("Правка первого", null, first.id(), null));
        assertThat(saved.configuration().agents()).hasSize(1);
        store.savePresetConfiguration(team.id(), new PresetModels.SaveVersion(1L, saved.configuration()));

        assertThat(store.snapshot(first.id()).graph().agents()).hasSize(1);
        var secondGraph = store.snapshot(second.id()).graph();
        assertThat(secondGraph.revision()).isEqualTo(1);
        assertThat(secondGraph.sourcePreset()).isEqualTo(selection);
        assertThat(secondGraph.agents()).hasSize(2);
    }

    @Test
    void pinsRunLabelAtStart() throws Exception {
        var project = project("repo");
        store.applyPreset(project.id(), new PresetModels.Apply("apply",
            new PresetModels.Selection("specialists", 1L), 0L, true));
        var initial = store.startRun(project.id(), new KernelModels.StartRun("first", "First", List.of(), null));
        store.renamePreset("specialists", "Команда после смены имени");
        var subsequent = store.startRun(project.id(), new KernelModels.StartRun("second", "Second", List.of(), null));
        var reopened = new KernelStore(data);

        assertThat(reopened.getRun(project.id(), initial.id()).presetAtStart().name()).isEqualTo("Команда специалистов");
        assertThat(subsequent.presetAtStart().name()).isEqualTo("Команда после смены имени");
        assertThat(subsequent.presetAtStart().selection()).isEqualTo(initial.presetAtStart().selection());
    }

    @Test
    void exportsOnlyPortableSettingsAndResolvesReferencesInTargetProject() throws Exception {
        var source = project("source");
        var allowed = project("allowed");
        var denied = project("denied");
        var graph = JSON.readTree("""
            {
              "id": "entry",
              "name": "Coordinator",
              "instructions": "Ask a colleague",
              "route": {
                "connectionId": "shared-connection", "model": "provider/model", "effort": "medium",
                "apiKey": "do-not-export-nested"
              },
              "mcpRefs": ["calendar"],
              "skillRefs": ["planner"],
              "permissions": ["list_peers", "file_read"],
              "fileRoots": ["src/forms"],
              "projectPath": "/path/to/source",
              "sessionHistory": ["do-not-export"]
            }
            """);
        store.saveGraph(source.id(), new KernelModels.SaveGraph("save", 0L, "entry", List.of(graph), List.of()));
        var preset = store.createPreset(new PresetModels.Create("Portable", null, source.id(), null));
        var exported = JSON.writeValueAsString(preset.configuration());
        assertThat(exported).doesNotContain("apiKey", "do-not-export", "/path", "sessionHistory");
        var agent = preset.configuration().agents().getFirst();
        assertThat(agent.route().model()).isEqualTo("provider/model");
        assertThat(agent.route().effort()).isEqualTo("medium");
        assertThat(agent.permissions()).containsExactly("list_peers", "file_read");
        assertThat(agent.skillRefs()).containsExactly("planner");
        assertThat(exported).contains("\"fileRoots\":[\"src/forms\"]");

        var withAccess = new KernelStore(data, (project, reference) -> project.id().equals(allowed.id()));
        var choice = new PresetModels.Selection(preset.id(), preset.version());
        assertThat(withAccess.previewPreset(allowed.id(), choice).unresolved()).isEmpty();
        assertThat(withAccess.previewPreset(denied.id(), choice).unresolved())
            .extracting(PresetModels.Reference::key).containsExactly("shared-connection", "planner", "calendar");
        var applied = withAccess.applyPreset(denied.id(), new PresetModels.Apply("apply", choice, 0L, true));
        assertThat(applied.agents().getFirst().path("fileRoots").valueStream().map(node -> node.stringValue()))
            .containsExactly("src/forms");
        assertThatThrownBy(() -> withAccess.startRun(denied.id(), new KernelModels.StartRun("attempt", "Run", List.of(), null)))
            .isInstanceOf(KernelProblem.class).hasMessage("Entry agent has unresolved preset references");
        withAccess.applyPreset(allowed.id(), new PresetModels.Apply("apply", choice, 0L, true));
        assertThat(withAccess.startRun(allowed.id(), new KernelModels.StartRun("attempt", "Run", List.of(), null))
            .presetAtStart().selection()).isEqualTo(choice);
    }

    @Test
    void practicalTeamsCanBePreviewedAndAppliedAndKeepEditsOnRestart() throws Exception {
        for (String id : List.of("quick-fix", "diagnosis", "documentation")) {
            var preset = store.getPreset(id, 1L);
            var project = project(id);
            var selection = new PresetModels.Selection(id, 1L);
            var preview = store.previewPreset(project.id(), selection);
            assertThat(preview.unresolved()).isEmpty();
            assertThat(preset.configuration().agents()).allMatch(agent -> !agent.instructions().isBlank());
            assertThat(preview.after().links()).isNotEmpty();
            assertThat(store.applyPreset(project.id(), new PresetModels.Apply("apply", selection,
                preview.before().revision(), true))).isEqualTo(preview.after());
        }
        store.renamePreset("quick-fix", "Моя команда");
        assertThat(new KernelStore(data).getPreset("quick-fix", 1L).name()).isEqualTo("Моя команда");
    }

    @Test
    void upgradingEditedV5LibraryPreservesPresetVersionsGraphsAndCustomTemplates() throws Exception {
        var project = project("in-use");
        var pinned = store.applyPreset(project.id(), new PresetModels.Apply("pinned",
            new PresetModels.Selection("quick-fix", 1L), 0L, true));
        // Recreate the v5 catalog while retaining the existing project and graph history.
        store.database().write(connection -> {
            KernelDatabase.execute(connection, "DROP TABLE builtin_preset_members");
            KernelDatabase.execute(connection, "DROP TABLE builtin_preset_heads");
            KernelDatabase.execute(connection, "DELETE FROM agent_templates");
            KernelDatabase.execute(connection, "DELETE FROM graph_preset_versions WHERE version > 1");
            KernelDatabase.execute(connection, "PRAGMA user_version=5");
            return null;
        });
        var edited = store.savePresetConfiguration("quick-fix", new PresetModels.SaveVersion(1L, PresetLibrary.empty()));
        var custom = store.createAgentTemplate(store.getPreset("artel", 1L).configuration().agents().getFirst());
        var upgraded = new KernelStore(data);
        assertThat(upgraded.getPreset("quick-fix", null)).isEqualTo(edited);
        assertThat(upgraded.snapshot(project.id()).graph()).isEqualTo(pinned);
        assertThat(upgraded.agentTemplates()).contains(custom);
        var team = upgraded.getPreset("documentation", null);
        var seed = team.configuration().agents().getFirst().sourceTemplate();
        upgraded.removeAgentTemplate(seed.templateId(), seed.version());
        var restarted = new KernelStore(data);
        assertThat(restarted.agentTemplates()).noneMatch(template -> template.id().equals(seed.templateId()));
        assertThat(restarted.getPreset("documentation", null)).isEqualTo(team);
    }

    @Test
    void migratesV1AndRetainsHistoricalCommandReplay() throws Exception {
        var old = temp.resolve("old.sqlite");
        var agent = JSON.createObjectNode().put("id", "entry").put("name", "Existing");
        String v1Payload = """
            {"commandId":"legacy","expectedRevision":0,"entryAgentId":"entry","agents":[{"id":"entry","name":"Existing"}],"links":[]}
            """.strip();
        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(v1Payload.getBytes(StandardCharsets.UTF_8)));
        String v1Result = """
            {"revision":1,"entryAgentId":"entry","agents":[{"id":"entry","name":"Existing"}],"links":[]}
            """;
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + old);
             var sql = connection.createStatement();
             var schema = getClass().getResourceAsStream("/kernel/schema-v1.sql")) {
            for (String statement : new String(schema.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                if (!statement.isBlank()) {
                    sql.execute(statement);
                }
            }
            sql.execute("PRAGMA user_version=1");
            KernelDatabase.execute(connection, "INSERT INTO projects (id, kind, directory, content) VALUES (?, ?, ?, ?)",
                "old", "repository", temp.toString(),
                JSON.writeValueAsString(new KernelModels.Project("old", "repository", temp.toString(), null)));
            KernelDatabase.execute(connection, "INSERT INTO graphs (project_id, revision, content) VALUES (?, ?, ?)",
                "old", 1, v1Result);
            KernelDatabase.execute(connection, "INSERT INTO commands VALUES (?, ?, ?, ?, ?)",
                "old", "legacy", "save_graph", fingerprint, v1Result);
        }

        var upgraded = new KernelStore(old);
        assertThat(upgraded.listPresets()).extracting(PresetModels.Preset::id).containsExactlyInAnyOrder(
            "artel", "specialists", "quick-fix", "diagnosis", "documentation");
        assertThat(upgraded.saveGraph("old", new KernelModels.SaveGraph("legacy", 0L, "entry", List.of(agent), List.of())))
            .isEqualTo(upgraded.snapshot("old").graph());
        assertThat(upgraded.snapshot("old").graph().revision()).isEqualTo(1);
    }

    private KernelModels.Project project(String name) throws Exception {
        var repo = Files.createDirectory(temp.resolve(name));
        var git = new ProcessBuilder("git", "-c", "init.templateDir=", "init", "--quiet", repo.toString())
            .redirectErrorStream(true).start();
        assertThat(git.waitFor()).isZero();
        var commit = new ProcessBuilder("git", "-C", repo.toString(), "-c", "user.name=Tests", "-c",
            "user.email=tests@example.invalid", "-c", "commit.gpgsign=false", "commit", "--quiet", "--allow-empty",
            "-m", "feat: fixture").redirectErrorStream(true).start();
        assertThat(commit.waitFor()).isZero();
        return store.openProject(repo.toString());
    }
}
