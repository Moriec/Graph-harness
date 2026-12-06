package dev.graphharness.kernel;

import static dev.graphharness.sandbox.WorkspaceTools.MAX_DOCUMENT_BYTES;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import dev.graphharness.sandbox.WorkspaceTools;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Only the repository root instructions and named, single-file project skills are editable. */
final class ProjectDocuments {
    record Catalog(String revision, String branch, List<String> skills) {}
    record Document(String revision, String branch, String content) {}
    record Edit(String skill, String expectedRevision, String expectedBranch, String content) {}

    private static final String SKILLS = ".agents/skills/";
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern WINDOWS_DEVICE = Pattern.compile("con|prn|aux|nul|com[1-9]|lpt[1-9]");
    private static final Pattern SKILL_FILE = Pattern.compile("\\.agents/skills/([a-z0-9][a-z0-9-]{0,63})/SKILL\\.md");
    private static final Object[] LOCKS = java.util.stream.IntStream.range(0, 32).mapToObj(i -> new Object()).toArray();
    private final Path root;
    private final String projectId;

    static Object writeLock(String projectId) {
        return LOCKS[Math.floorMod(projectId.hashCode(), LOCKS.length)];
    }

    ProjectDocuments(KernelModels.Project project) {
        if (!"repository".equals(project.kind()) || project.directory() == null) {
            throw KernelProblem.invalid("Документы доступны только для проекта с Git-репозиторием.");
        }
        if (!KernelGit.repository(project.directory()).equals(project.directory())) {
            throw KernelProblem.invalid("Рабочий каталог проекта изменился.");
        }
        root = Path.of(project.directory());
        projectId = project.id();
    }

    Catalog list() {
        return access(() -> {
            String revision = head();
            var skills = new ArrayList<String>();
            String listing = new String(RepositoryGit.run(root, null,
                List.of("ls-tree", "-r", "-z", revision, "--", ".agents/skills"), 1024 * 1024), UTF_8);
            for (String line : listing.split("\u0000")) {
                int tab = line.indexOf('\t');
                if (tab < 0 || !line.startsWith("100")) continue;
                var match = SKILL_FILE.matcher(line.substring(tab + 1));
                if (match.matches() && !WINDOWS_DEVICE.matcher(match.group(1)).matches()) skills.add(match.group(1));
            }
            return new Catalog(revision, branch(), List.copyOf(skills));
        });
    }

    Document read(String skill) {
        String path = path(skill);
        return access(() -> {
            String revision = head();
            var entry = entry(revision, path);
            return new Document(revision, branch(), entry == null ? null : content(entry));
        });
    }

    Document save(Edit edit) {
        String path = path(edit.skill());
        if (edit.content() == null || edit.content().isBlank() || edit.content().contains("\0")
                || edit.content().getBytes(UTF_8).length > MAX_DOCUMENT_BYTES) {
            throw KernelProblem.invalid("Нужен непустой текст UTF-8 размером до 24 000 байт.");
        }
        if (edit.skill() != null) {
            try { WorkspaceTools.validateSkill(edit.skill(), edit.content()); }
            catch (IllegalArgumentException invalid) {
                throw KernelProblem.invalid("В начале SKILL.md нужны YAML-поля name (точное имя навыка) и description.");
            }
        }
        synchronized (writeLock(projectId)) {
            return access(() -> saveChecked(edit, path));
        }
    }

    private Document saveChecked(Edit edit, String path) throws IOException, InterruptedException {
        String revision = head();
        String branch = branch();
        if (!branch.startsWith("refs/heads/")) throw KernelProblem.invalid("Для сохранения выберите локальную ветку Git.");
        if (!revision.equals(edit.expectedRevision()) || !branch.equals(edit.expectedBranch())) throw changed();
        String previous = entry(revision, path);
        verifyPath(revision, path, previous);
        if (previous != null && content(previous).equals(edit.content())) return new Document(revision, branch, edit.content());
        Path temporary = Files.createTempDirectory("graph-project-document-");
        Path input = temporary.resolve("content");
        Path index = temporary.resolve("index");
        try {
            Files.writeString(input, edit.content());
            String blob = git(null, "hash-object", "-w", "--no-filters", "--", input.toString());
            git(index, "read-tree", revision);
            String mode = previous == null ? "100644" : previous.substring(0, 6);
            git(index, "update-index", "--add", "--cacheinfo", mode + "," + blob + "," + path);
            String tree = git(index, "write-tree");
            String commit = git(null, "-c", "user.name=Graph Harness", "-c", "user.email=graph-harness@localhost",
                "-c", "commit.gpgSign=false", "commit-tree", tree, "-p", revision, "-m", "Update " + path);
            publish(revision, branch, commit, path, previous);
            return new Document(commit, branch, edit.content());
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(index.resolveSibling("index.lock"));
            Files.deleteIfExists(index);
            Files.deleteIfExists(temporary);
        }
    }

    private void publish(String revision, String branch, String commit, String path, String previous)
            throws IOException, InterruptedException {
        // Preparing a ref transaction locks HEAD and its branch. The expected old commit guards
        // concurrent writers, including a different service process editing the same repository.
        var process = RepositoryGit.start(root, null, List.of("update-ref", "-m", "Update " + path, "--stdin"));
        process.onExit().orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .exceptionally(timeout -> process.destroyForcibly());
        boolean checkedOut = false;
        try (var input = process.outputWriter(UTF_8); var reply = process.inputReader(UTF_8)) {
            input.write("start\nupdate HEAD " + commit + " " + revision + "\nprepare\n");
            input.flush();
            if (!"start: ok".equals(reply.readLine()) || !"prepare: ok".equals(reply.readLine())) throw changed();
            if (!branch.equals(branch())) throw changed();
            verifyPath(revision, path, previous);
            try {
                worktreeGit("read-tree", "-m", "-u", revision, commit);
            } catch (IOException conflict) { throw changed(); }
            checkedOut = true;
            input.write("commit\n");
            input.flush();
            if (!"commit: ok".equals(reply.readLine()) && !head().equals(commit)) {
                throw new IOException("Git did not confirm the document commit");
            }
        } catch (IOException failure) {
            if (checkedOut && revision.equals(head()) && branch.equals(branch())) {
                // Ref publication failed. A two-tree checkout restores only the file just changed.
                worktreeGit("read-tree", "-m", "-u", commit, revision);
            } else if (checkedOut && commit.equals(head())) {
                return;
            }
            throw failure;
        } finally {
            // Closing the input aborts an uncommitted transaction and releases the Git locks.
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
        }
    }

    private String branch() throws IOException, InterruptedException {
        return git(null, "rev-parse", "--symbolic-full-name", "HEAD");
    }

    private void verifyPath(String revision, String path, String previous) throws IOException, InterruptedException {
        Path gitDir = Path.of(git(null, "rev-parse", "--absolute-git-dir"));
        for (String marker : List.of("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "BISECT_LOG",
                "rebase-merge", "rebase-apply", "sequencer")) {
            if (Files.exists(gitDir.resolve(marker), NOFOLLOW_LINKS)) {
                throw KernelProblem.conflict("document_conflict", "Сначала завершите текущую операцию Git.");
            }
        }
        // Both views matter when an owner has staged a different .gitattributes. No operation
        // which reads or checks out a worktree file runs before these checks.
        verifyFilter(path, git(null, "check-attr", "--cached", "filter", "--", path));
        verifyFilter(path, git(null, "check-attr", "filter", "--", path));
        Path relative = Path.of(path);
        Path parent = root;
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            parent = parent.resolve(relative.getName(i));
            String relativeParent = relative.subpath(0, i + 1).toString().replace(java.io.File.separatorChar, '/');
            String node = git(null, "ls-tree", revision, "--", relativeParent);
            if ((!node.isEmpty() && !node.startsWith("040000 tree "))
                    || (Files.exists(parent, NOFOLLOW_LINKS) && !Files.isDirectory(parent, NOFOLLOW_LINKS))
                    || Files.exists(parent.resolve(".git"), NOFOLLOW_LINKS)) {
                throw KernelProblem.invalid("Каталог навыка содержит ссылку, файл или вложенный репозиторий.");
            }
        }
        Path target = root.resolve(relative);
        if (previous == null ? Files.exists(target, NOFOLLOW_LINKS) : !Files.isRegularFile(target, NOFOLLOW_LINKS)) {
            throw changed();
        }
        String flags = git(null, "ls-files", "-v", "--", path);
        if (!flags.isEmpty() && !flags.equals("H " + path)) throw changed();
        if (!worktreeGit("status", "--porcelain", "--ignore-submodules=all", "--untracked-files=all", "--", path).isEmpty()) {
            throw changed();
        }
    }

    private static void verifyFilter(String path, String attributes) {
        if (!attributes.equals(path + ": filter: unspecified") && !attributes.equals(path + ": filter: unset")) {
            throw KernelProblem.invalid("Документ использует внешний Git-фильтр.");
        }
    }

    private String worktreeGit(String... args) throws IOException, InterruptedException {
        var safeArgs = new ArrayList<>(List.of("-c", "submodule.recurse=false", "-c", "core.untrackedCache=false"));
        // A checkout can inspect dirty, unrelated index entries. Disable configured external
        // filter commands there as well, even when the edited document has no filter attribute.
        String keys = git(null, "config", "--null", "--name-only", "--list");
        for (String key : keys.split("\u0000")) {
            if (key.startsWith("filter.") && (key.endsWith(".clean") || key.endsWith(".smudge")
                    || key.endsWith(".process") || key.endsWith(".required"))) {
                safeArgs.add("-c");
                safeArgs.add(key + (key.endsWith(".required") ? "=false" : "="));
            }
        }
        safeArgs.addAll(List.of(args));
        return git(null, safeArgs.toArray(String[]::new));
    }

    private String head() { return KernelGit.base(root.toString(), null); }

    private String entry(String revision, String path) throws IOException, InterruptedException {
        String line = git(null, "ls-tree", revision, "--", path);
        if (line.isEmpty()) return null;
        if (!line.startsWith("100644 blob ") && !line.startsWith("100755 blob ")) {
            throw KernelProblem.invalid("Документ должен быть обычным файлом.");
        }
        return line;
    }

    private String content(String entry) throws IOException, InterruptedException {
        String blob = entry.substring(12, entry.indexOf('\t'));
        if (Long.parseLong(git(null, "cat-file", "-s", blob)) > MAX_DOCUMENT_BYTES) {
            throw KernelProblem.invalid("Размер документа превышает 24 000 байт.");
        }
        byte[] bytes = RepositoryGit.run(root, null, List.of("cat-file", "blob", blob), MAX_DOCUMENT_BYTES);
        try { return UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw KernelProblem.invalid("Нужен текст UTF-8."); }
    }

    private String git(Path index, String... args) throws IOException, InterruptedException {
        return new String(RepositoryGit.run(root, index, List.of(args), 65_536), UTF_8).stripTrailing();
    }

    private static String path(String skill) {
        if (skill == null) return "AGENTS.md";
        if (!NAME.matcher(skill).matches() || WINDOWS_DEVICE.matcher(skill).matches()) {
            throw KernelProblem.invalid("Имя навыка должно содержать до 64 строчных латинских букв, цифр и дефисов.");
        }
        return SKILLS + skill + "/SKILL.md";
    }

    private static KernelProblem changed() {
        return KernelProblem.conflict("document_conflict",
            "Документ или версия Git изменилась. Проверьте локальные изменения и заново откройте документ.");
    }

    private interface Operation<T> { T run() throws IOException, InterruptedException; }
    private static <T> T access(Operation<T> operation) {
        try { return operation.run(); }
        catch (IOException failure) { throw KernelProblem.unavailable("Не удалось прочитать или записать документ Git.", failure); }
        catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw KernelProblem.unavailable("Работа с Git прервана.", stopped);
        }
    }
}
