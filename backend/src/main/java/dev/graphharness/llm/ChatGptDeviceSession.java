package dev.graphharness.llm;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
class ChatGptDeviceSession {
    private static final Logger LOG = LoggerFactory.getLogger(ChatGptDeviceSession.class);
    private static final String VERIFY_URL = "https://auth.openai.com/codex/device";
    private static final String AUTH_FILE = "auth.json";

    record State(String status, String message, String verificationUrl, String userCode) { }

    private record Configuration(String tokenDirectory, String tokenKey) { }
    private record Attempt(Path directory, LiteLlmProcess.Child child) { }

    private final LlmStore store;
    private final LiteLlmProcess processes;
    private final ManagedLiteLlm proxy;
    private Attempt attempt;
    private State state = idle();

    ChatGptDeviceSession(LlmStore store, LiteLlmProcess processes, ManagedLiteLlm proxy) {
        this.store = store;
        this.processes = processes;
        this.proxy = proxy;
    }

    synchronized State state() {
        return state;
    }

    boolean connected() {
        return Files.isRegularFile(store.deviceDirectory().resolve(AUTH_FILE), LinkOption.NOFOLLOW_LINKS);
    }

    synchronized void start() {
        if (attempt != null) {
            throw new LlmProblem(HttpStatus.CONFLICT, "sign_in_pending", "Вход через ChatGPT уже открыт.");
        }
        Path directory = null;
        try {
            Path root = Files.createDirectories(store.deviceRoot());
            directory = Files.createTempDirectory(root, "sign-in-");
            var child = processes.launch("sign-in", new Configuration(directory.toString(), store.deviceKey()));
            var started = new Attempt(directory, child);
            attempt = started;
            state = pending(null);
            child.readEvents(event -> handle(started, event), () -> finish(started, "sign-in-failed"));
        } catch (IOException exception) {
            erase(directory);
            throw storageProblem();
        } catch (LlmProblem problem) {
            erase(directory);
            throw problem;
        }
    }

    @PreDestroy
    synchronized void cancel() {
        state = idle();
        var previous = attempt;
        attempt = null;
        if (previous != null) {
            previous.child().close();
            erase(previous.directory());
        }
    }

    void signOut(Runnable forget) {
        proxy.reset(() -> {
            synchronized (this) {
                cancel();
                try {
                    Files.deleteIfExists(store.deviceDirectory().resolve(AUTH_FILE));
                } catch (IOException exception) {
                    throw storageProblem();
                }
                forget.run();
            }
        });
    }

    private void handle(Attempt started, JsonNode event) {
        switch (event.path("event").stringValue("")) {
            case "device-code" -> displayCode(started, event);
            case "signed-in" -> install(started);
            case "error" -> finish(started, event.path("code").stringValue(""));
            default -> { }
        }
    }

    private synchronized void displayCode(Attempt started, JsonNode event) {
        if (attempt != started) {
            return;
        }
        String code = event.path("userCode").stringValue("");
        if (VERIFY_URL.equals(event.path("url").stringValue("")) && code.matches("[A-Z0-9-]{4,32}")) {
            state = pending(code);
        } else {
            finish(started, "sign-in-failed");
        }
    }

    private void install(Attempt started) {
        proxy.reset(() -> {
            synchronized (this) {
                if (attempt != started) {
                    return;
                }
                try {
                    Path active = Files.createDirectories(store.deviceDirectory());
                    Files.move(started.directory().resolve(AUTH_FILE), active.resolve(AUTH_FILE),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    finish(started, null);
                } catch (IOException exception) {
                    finish(started, "token-storage-failed");
                }
            }
        });
    }

    private synchronized void finish(Attempt started, String error) {
        if (attempt != started) {
            return;
        }
        attempt = null;
        state = error == null ? idle() : new State("ERROR", errorMessage(error), null, null);
        started.child().close();
        erase(started.directory());
    }

    private static State idle() {
        return new State("IDLE", null, null, null);
    }

    private static State pending(String code) {
        return new State("PENDING", null, code == null ? null : VERIFY_URL, code);
    }

    private static String errorMessage(String error) {
        return switch (error) {
            case "device-code-unavailable" -> "В настройках безопасности ChatGPT разреши вход по коду устройства и повтори.";
            case "device-code-expired" -> "Код входа истёк. Запроси новый код.";
            case "token-storage-failed" -> storageProblem().getMessage();
            default -> "Вход через ChatGPT не завершился. Проверь подключение и повтори.";
        };
    }

    private static LlmProblem storageProblem() {
        return new LlmProblem(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable",
            "Harness не смог сохранить или удалить сессию ChatGPT.");
    }

    static void erase(Path directory) {
        if (directory == null || Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException exception) {
            LOG.warn("Could not remove temporary ChatGPT sign-in data");
        }
    }
}
