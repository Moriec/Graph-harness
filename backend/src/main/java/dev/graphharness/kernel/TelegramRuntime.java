package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelModels.Project;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class TelegramRuntime {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(TelegramRuntime.class);
    private static final JsonMapper JSON = new JsonMapper();
    private final OwnerChannel channel;
    private final ScheduleLookup schedule;
    private final String tokenFile;
    private final String localToken;
    private final boolean useModel;
    private TelegramApi telegram;
    private HttpClient loopback;
    private Thread polling;
    private Thread delivery;

    TelegramRuntime(OwnerChannel channel, ScheduleLookup schedule, @Value("${HARNESS_TELEGRAM_TOKEN_FILE:}") String tokenFile,
                    @Value("${harness.api.token}") String localToken,
                    @Value("${HARNESS_TELEGRAM_RUN_TURNS:false}") boolean useModel) {
        this.channel = channel;
        this.schedule = schedule;
        this.tokenFile = tokenFile;
        this.localToken = localToken;
        this.useModel = useModel;
    }

    @EventListener
    void start(ApplicationReadyEvent event) {
        if (tokenFile.isBlank()) {
            return;
        }
        try {
            String token = Files.readString(Path.of(tokenFile)).strip();
            telegram = new TelegramApi(URI.create("https://api.telegram.org"), token);
            channel.recoverDeliveries();
        } catch (IOException | IllegalArgumentException | KernelProblem failure) {
            LOG.warn("Telegram channel configuration is unavailable");
            return;
        }
        int port = event.getApplicationContext().getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        if (useModel) {
            loopback = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        }
        polling = Thread.ofVirtual().name("telegram-updates").start(() -> poll(port));
        delivery = Thread.ofVirtual().name("telegram-outbox").start(this::deliver);
    }

    private void poll(int port) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    for (var update : telegram.updates(channel.offset())) {
                        channel.receive(update, (project, command, text) -> {
                            if ("/schedule".equalsIgnoreCase(text.strip())
                                    || !useModel && ScheduleLookup.handles(text)) {
                                return schedule.reply(project, command, text);
                            }
                            return useModel ? modelReply(port, project, command, text) : null;
                        });
                    }
                } catch (TelegramApi.Failure failure) {
                    LOG.warn("Telegram updates are temporarily unavailable");
                    Thread.sleep(Duration.ofSeconds(Math.max(2, failure.retrySeconds())));
                } catch (KernelProblem failure) {
                    LOG.warn("Telegram update could not be stored");
                    Thread.sleep(Duration.ofSeconds(2));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void deliver() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    channel.publishReminders();
                    channel.publishCompletedTransfers();
                    var next = channel.reserveDelivery();
                    if (next == null) {
                        Thread.sleep(500);
                        continue;
                    }
                    try {
                        channel.sent(next.id(), telegram.send(next.chatId(), next.text()));
                    } catch (TelegramApi.Failure failure) {
                        channel.failed(next.id(), failure.retrySeconds() > 0);
                        Thread.sleep(Duration.ofSeconds(Math.max(1, failure.retrySeconds())));
                    }
                } catch (KernelProblem failure) {
                    // A send with a lost local acknowledgement remains reserved until restart reconciliation.
                    LOG.warn("Telegram delivery state could not be saved");
                    Thread.sleep(Duration.ofSeconds(2));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private String modelReply(int port, Project project, String command, String text) {
        var url = URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/projects/" + project.id() + "/sessions/"
            + project.personalSessionId() + "/turns");
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(95))
            .header("Authorization", "Bearer " + localToken).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("commandId", command, "text", text))))
            .build();
        try {
            var result = loopback.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() == 404) {
                return null;
            }
            if (result.statusCode() == 200) {
                var body = JSON.readTree(result.body());
                String reply = body.path("text").asString(null);
                return reply == null || reply.isBlank() ? "Состояние личной сессии: " + body.path("state").asString("unknown") : reply;
            }
        } catch (IOException | JacksonException failure) {
            return "Ответ модели пока не подтверждён. История доступна в личной сессии.";
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return "Ответ модели пока не подтверждён. История доступна в личной сессии.";
        }
        return "Ответ модели недоступен. Проверьте личную сессию.";
    }

    @PreDestroy
    void close() {
        if (polling != null) {
            polling.interrupt();
        }
        if (delivery != null) {
            delivery.interrupt();
        }
        if (loopback != null) {
            loopback.shutdownNow();
        }
        if (telegram != null) {
            telegram.close();
        }
    }
}
