package dev.graphharness.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named="HARNESS_FILES_TEST",matches="1")
class WorkspaceToolsTest {
    @TempDir Path temp;

    @Test void checksTheWholeSnapshotBeforeReplacingAnUnchangedFragment() throws Exception {
        Path copies = Files.createDirectory(temp.resolve("copies"));
        Path copy = Files.createDirectory(copies.resolve("run"));
        Path form = Files.writeString(copy.resolve("form.html"), "prefix original suffix");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(form)));
        Files.writeString(form, "changed prefix original suffix");
        var tools = new WorkspaceTools(new ContainerRunner(copies), copy, Set.of("file_edit"), List.of());

        assertThrows(IllegalArgumentException.class, () -> tools.edit("form.html", "original", "edited", digest));
        assertThrows(IllegalArgumentException.class, () -> tools.edit("form.html", "original", "edited"));
        assertEquals("changed prefix original suffix", Files.readString(form));

        String unicode = "ж".repeat(11_999) + "xy";
        Files.writeString(form, unicode);
        String unicodeDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(unicode.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> tools.edit("form.html", "xy", "xyz", unicodeDigest));
        assertEquals(unicode, Files.readString(form));
    }

    @Test void nestedInstructionsSelectedSkillAndScopedEdit() throws Exception {
        Path copies = Files.createDirectory(temp.resolve("copies"));
        Path copy = Files.createDirectory(copies.resolve("run"));
        Files.createDirectory(copy.resolve("src"));
        Files.writeString(copy.resolve("AGENTS.md"),"root defaults");
        Files.writeString(copy.resolve("src/AGENTS.md"),"nested overrides");
        Files.writeString(copy.resolve("src/form.js"),"before");
        Path skill = Files.createDirectories(copy.resolve(".agents/skills/ui"));
        Files.writeString(skill.resolve("SKILL.md"),"---\nname: \"ui\"\ndescription: >\n  Check forms\n---\nUse keyboard testing.");
        Path outside = Files.writeString(temp.resolve("marker"),"private");
        Files.createSymbolicLink(copy.resolve("other"),outside);
        var runner = new ContainerRunner(copies);
        var reader = new WorkspaceTools(runner,copy,Set.of("file_read","file_tree"),List.of("ui"));
        assertTrue(reader.tree("src").toString().contains("form.js"));
        var result = reader.read("src/form.js");
        assertEquals("before",result.path("text").asString());
        assertEquals("root defaults", result.path("instructions").get(0).path("text").asString());
        assertEquals("nested overrides", result.path("instructions").get(1).path("text").asString());
        assertTrue(result.path("skills").get(0).path("text").asString().contains("keyboard"));
        assertThrows(SecurityException.class,()->reader.edit("src/form.js","before","after"));
        assertThrows(IllegalArgumentException.class,()->reader.read("../marker"));
        assertThrows(IllegalArgumentException.class,()->reader.read("other"));
        var scoped = new WorkspaceTools(runner,copy,Set.of("file_read"),List.of(),List.of("src"));
        assertThrows(SecurityException.class, () -> scoped.read("AGENTS.md"));
        assertEquals(1, scoped.read("src/form.js").path("instructions").size());
        var writer = new WorkspaceTools(runner,copy,Set.of("file_edit"),List.of());
        writer.edit("src/form.js","before","after");
        assertEquals("after",Files.readString(copy.resolve("src/form.js")));
        assertThrows(IllegalArgumentException.class,()->writer.edit("src/form.js","before","stale"));
    }
}
