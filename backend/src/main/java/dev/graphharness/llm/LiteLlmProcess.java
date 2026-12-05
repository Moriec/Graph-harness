package dev.graphharness.llm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class LiteLlmProcess {
    private static final String EVENT_PREFIX = "HARNESS_LITELLM ";
    private static final Set<String> ENVIRONMENT = Set.of(
        "SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE",
        "LANG", "LC_ALL", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY",
        "SSL_CERT_FILE", "SSL_CERT_DIR", "REQUESTS_CA_BUNDLE"
    );
    private final JsonMapper json = JsonMapper.builder().build();
    private final String python;
    private final String bridge;

    LiteLlmProcess(@Value("${HARNESS_LITELLM_PYTHON:}") String python,
                   @Value("${HARNESS_LITELLM_BRIDGE:}") String bridge) {
        this.python = python;
        this.bridge = bridge;
    }

    Child launch(String command, Object configuration) {
        if (python.isBlank() || bridge.isBlank() || !Files.isRegularFile(Path.of(python))
                || !Files.isRegularFile(Path.of(bridge))) {
            throw new LlmProblem(HttpStatus.SERVICE_UNAVAILABLE, "litellm_runtime_missing",
                "В этой сборке Harness отсутствует встроенный LiteLLM.");
        }
        Process child = null;
        try {
            var builder = new ProcessBuilder(List.of(python, "-I", "-B", "-X", "utf8", bridge, command))
                .directory(Path.of(bridge).toAbsolutePath().getParent().toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().keySet().removeIf(name -> !ENVIRONMENT.contains(name.toUpperCase(Locale.ROOT)));
            child = builder.start();
            var stdin = child.getOutputStream();
            stdin.write(json.writeValueAsBytes(configuration));
            stdin.write('\n');
            stdin.flush();
            return new Child(child);
        } catch (Exception error) {
            if (child != null) {
                child.destroyForcibly();
            }
            throw unavailable();
        }
    }

    final class Child implements AutoCloseable {
        private final Process process;

        private Child(Process process) {
            this.process = process;
        }

        boolean alive() {
            return process.isAlive();
        }

        void readEvents(Consumer<JsonNode> event, Runnable finished) {
            Thread.startVirtualThread(() -> {
                try (var reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith(EVENT_PREFIX)) {
                            event.accept(json.readTree(line.substring(EVENT_PREFIX.length())));
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Process output may include provider details. Only protocol events are used.
                } finally {
                    finished.run();
                }
            });
        }

        @Override
        public void close() {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // A process that already exited has closed its input.
            }
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    static LlmProblem unavailable() {
        return new LlmProblem(HttpStatus.SERVICE_UNAVAILABLE, "litellm_unavailable",
            "Встроенный LiteLLM недоступен. Повтори запрос или перезапусти Harness.");
    }
}
