package dev.graphharness.kernel;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.regex.Pattern;

final class ManagedProject {
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N} ._-]{0,79}");
    private static final Pattern DEVICE = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?");
    private static final String RECEIPT = "graph-harness-create-id";

    private ManagedProject() {}

    static synchronized KernelModels.Project create(KernelStore store, Path root, String name, UUID id) {
        if (id == null || name == null || !NAME.matcher(name).matches() || name.endsWith(".") || name.endsWith(" ")
                || DEVICE.matcher(name).matches()) {
            throw KernelProblem.invalid("Введите название до 80 символов. Используйте буквы, цифры, пробелы, точки, дефисы или подчёркивания.");
        }
        try {
            Path parent = Files.createDirectories(root).toRealPath();
            Path target = parent.resolve(name);
            rememberRequest(store, id, target);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                initialize(parent, target, id);
            }
            Path gitDir = target.resolve(".git");
            Path receipt = gitDir.resolve(RECEIPT);
            if (Files.isSymbolicLink(target) || Files.isSymbolicLink(gitDir)
                    || !Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(receipt) != 36 || !id.toString().equals(Files.readString(receipt))) {
                throw KernelProblem.conflict("project_name_taken", "Это имя папки уже занято. Выберите другое имя или откройте существующий проект.");
            }
            return store.openProject(target.toString(), false);
        } catch (IOException e) {
            throw KernelProblem.unavailable("Не удалось создать проект в каталоге службы.", e);
        }
    }

    private static void rememberRequest(KernelStore store, UUID id, Path target) {
        store.database().write(connection -> {
            if (KernelDatabase.one(connection, """
                    SELECT 1 FROM projects p JOIN detached_projects d ON d.project_id=p.id WHERE p.directory=?
                    """, row -> true, target.toString()) != null) {
                throw KernelProblem.conflict("project_detached", "Проект убран из списка. Откройте его папку, чтобы восстановить.");
            }
            KernelDatabase.execute(connection, """
                CREATE TABLE IF NOT EXISTS managed_project_requests (
                    command_id TEXT PRIMARY KEY, directory TEXT NOT NULL
                )
                """);
            KernelDatabase.execute(connection, """
                INSERT INTO managed_project_requests(command_id, directory) VALUES (?, ?)
                ON CONFLICT(command_id) DO NOTHING
                """, id.toString(), target.toString());
            String saved = KernelDatabase.one(connection, "SELECT directory FROM managed_project_requests WHERE command_id=?",
                row -> row.getString(1), id.toString());
            if (!target.toString().equals(saved)) {
                throw KernelProblem.conflict("id_conflict", "Этот запрос уже использован для другого проекта.");
            }
            return null;
        });
    }

    private static void initialize(Path parent, Path target, UUID id) throws IOException {
        Path staging = Files.createTempDirectory(parent, ".new-project-");
        try {
            KernelGit.command(staging, "Не удалось создать Git-репозиторий.", "init", "--quiet", "--template=", "--initial-branch=main");
            KernelGit.command(staging, "Не удалось сохранить начальную версию.", "-c", "user.name=Graph Harness",
                "-c", "user.email=graph-harness@localhost", "-c", "commit.gpgSign=false", "-c", "core.hooksPath=" + staging.resolve("no-hooks"),
                "commit", "--allow-empty", "--quiet", "-m", "Initial project");
            Files.writeString(staging.resolve(".git").resolve(RECEIPT), id.toString());
            try {
                Files.move(staging, target);
            } catch (FileAlreadyExistsException concurrentCreation) {
                // The caller verifies the winning request's receipt before opening.
            }
        } finally {
            if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.walk(staging)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(file);
                    }
                }
            }
        }
    }
}
