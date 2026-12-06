package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.graphharness.HarnessApplication;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class TelegramSettingsTest {
    private static final JsonMapper JSON = new JsonMapper();
    @TempDir Path data;

    private static final String TOKEN = "123456:test-private";
    private static final String OTHER = "789012:other-private";
    private HttpServer server;
    private final AtomicReference<CountDownLatch> pendingSend = new AtomicReference<>();
    private final AtomicInteger validations = new AtomicInteger();
    private final AtomicInteger sends = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean refuseDelivery = new java.util.concurrent.atomic.AtomicBoolean();
    private final AtomicInteger polls = new AtomicInteger();
    private final AtomicInteger otherPolls = new AtomicInteger();
    private final AtomicReference<String> update = new AtomicReference<>("[]");
    private final AtomicReference<String> sent = new AtomicReference<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeEndpoint {
        @Bean @Primary
        TelegramApi.Factory localApi(@Value("${test.telegram.host}") URI host) {
            return new TelegramApi.Factory() {
                @Override TelegramApi open(String token) { return new TelegramApi(host, token); }
            };
        }
    }

    @BeforeEach
    void telegram() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            try (exchange) {
                String[] path = exchange.getRequestURI().getPath().split("/");
                String token = path[1].substring(3);
                boolean other = OTHER.equals(token);
                if (path[2].equals("getMe")) validations.incrementAndGet();
                if (path[2].equals("sendMessage")) sends.incrementAndGet();
                int status = 200;
                String body;
                if (!(TOKEN.equals(token) || other || token.equals("123456:renewed")) || (refuseDelivery.get() && !path[2].equals("getUpdates"))) {
                    status = 401;
                    body = "{\"ok\":false,\"description\":\"" + token + "\"}";
                } else {
                    String result = switch (path[2]) {
                        case "getMe" -> """
                            {"id":%d,"is_bot":true,"username":"%s"}
                            """.formatted(other ? 789012 : 123456, other ? "OtherFixtureBot" : "FixtureBot");
                        case "getUpdates" -> {
                            if (other) otherPolls.incrementAndGet();
                            polls.incrementAndGet();
                            try { Thread.sleep(25); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                            yield update.getAndSet("[]");
                        }
                        case "sendMessage" -> {
                            var latch = pendingSend.get();
                            if (latch != null) {
                                try { latch.await(8, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                            }
                            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                            yield "{\"message_id\":55}";
                        }
                        default -> throw new AssertionError("Unexpected Bot API method");
                    };
                    body = "{\"ok\":true,\"result\":" + result + "}";
                }
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopTelegram() { server.stop(0); }

    private ConfigurableApplicationContext start(String... overrides) {
        var args = new ArrayList<>(List.of("--server.port=0", "--harness.api.token=local-test",
            "--HARNESS_KERNEL_DB_FILE=" + data.resolve("kernel.sqlite"),
            "--HARNESS_LLM_STORAGE_FILE=" + data.resolve("vault.enc"),
            "--test.telegram.host=http://127.0.0.1:" + server.getAddress().getPort()));
        if (java.util.Arrays.stream(overrides).noneMatch(arg -> arg.startsWith("--HARNESS_TELEGRAM_TOKEN_FILE="))) {
            args.add("--HARNESS_TELEGRAM_TOKEN_FILE=");
        }
        if (java.util.Arrays.stream(overrides).noneMatch(arg -> arg.startsWith("--HARNESS_LLM_STORAGE_KEY="))) {
            args.add("--HARNESS_LLM_STORAGE_KEY=" + Base64.getUrlEncoder().encodeToString(new byte[32]));
        }
        args.addAll(List.of(overrides));
        return new SpringApplicationBuilder(HarnessApplication.class, FakeEndpoint.class).run(args.toArray(String[]::new));
    }

    private HttpResponse<String> configure(ConfigurableApplicationContext app, String token) throws Exception {
        return request(app, "PUT", "", JSON.writeValueAsString(java.util.Map.of("token", token)));
    }

    private HttpResponse<String> request(ConfigurableApplicationContext app, String method, String path, String body) throws Exception {
        var port = app.getEnvironment().getRequiredProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/personal/telegram" + path))
            .header("Authorization", "Bearer local-test").header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void exposesConfigurationStatusForAnEmptyProfile() throws Exception {
        try (var app = start()) {
            var response = request(app, "GET", "", null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
                {"bound":false,"configured":false,"botUsername":null,"modelReplies":false,"managedExternally":false}
                """));
        }
    }

    @Test
    void validatesBeforeActivatingBindsAndResumesOnlyTheSameBotAfterRestart() throws Exception {
        try (var app = start()) {
            var invalid = configure(app, "123456:not-valid");
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(invalid.body()).doesNotContain("not-valid");
            assertThat(polls.get()).isZero();

            var configured = configure(app, TOKEN);
            assertThat(configured.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(configured.body())).isEqualTo(JSON.readTree("""
                {"bound":false,"configured":true,"botUsername":"FixtureBot","modelReplies":true,"managedExternally":false}
                """));
            var binding = request(app, "POST", "/bind", null);
            assertThat(binding.statusCode()).isEqualTo(200);
            var code = JSON.readTree(binding.body()).path("code").stringValue();
            assertThat(JSON.readTree(binding.body()).path("expiresAt").asString()).isNotBlank();
            update.set("""
                [{"update_id":5,"message":{"chat":{"type":"private","id":101},"from":{"id":101},"text":"/bind %s"}}]
                """.formatted(code));
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sent.get() != null);
            assertThat(sent.get()).contains("Привязка подтверждена");
            assertThat(configure(app, OTHER).statusCode()).isEqualTo(409);
            assertThat(configure(app, "123456:renewed").statusCode()).isEqualTo(200);
        }
        try (var files = Files.list(data)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1))
                    .doesNotContain(TOKEN, OTHER, "123456:renewed");
            }
        }
        int lastPoll = polls.get();
        try (var restarted = start()) {
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> polls.get() > lastPoll);
            var response = request(restarted, "GET", "", null);
            assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
                {"bound":true,"configured":true,"botUsername":"FixtureBot","modelReplies":true,"managedExternally":false}
                """));
            assertThat(configure(restarted, OTHER).statusCode()).isEqualTo(409);
            assertThat(otherPolls.get()).isZero();
            try (var secondInstance = start()) {
                assertThat(configure(secondInstance, TOKEN).statusCode()).isEqualTo(409);
            }
        }
    }

    @Test
    void replacementRequiresNewConfirmationAndFreshBindingAndIsolatesOverlappingUpdates() throws Exception {
        try (var app = start()) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
            var channel = app.getBean(OwnerChannel.class);
            var store = app.getBean(KernelStore.class);
            var firstCode = channel.newBinding().code();
            channel.receive(new OwnerChannel.Incoming(10, 100, 100, null, "/bind " + firstCode, true));
            channel.receive(new OwnerChannel.Incoming(11, 100, 100, null, "Old message", true));
            var previousReminder = channel.remind(new OwnerChannel.NewReminder("old-reminder", "Old reminder",
                "2099-12-01T10:00", "UTC"));
            var project = store.openPersonal();
            assertThat(preview(app, "789012:wrong").statusCode()).isEqualTo(400);
            assertThat(preview(app, TOKEN).statusCode()).isEqualTo(409);
            var first = preview(app, OTHER);
            assertThat(first.statusCode()).isEqualTo(200);
            var preview = preview(app, OTHER);
            var result = JSON.readTree(preview.body());
            assertThat(result.path("botUsername").asString()).isEqualTo("OtherFixtureBot");
            assertThat(preview.body()).doesNotContain(OTHER);
            assertThat(otherPolls.get()).isZero();
            assertThat(confirm(app, JSON.readTree(first.body()).path("confirmationId").asString()).statusCode()).isEqualTo(409);
            assertThat(channel.owner()).isEqualTo(new OwnerChannel.Owner(100, 100));
            var id = result.path("confirmationId").asString();
            var changed = confirm(app, id);
            assertThat(changed.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(changed.body()).path("bound").asBoolean()).isFalse();
            assertThat(confirm(app, id).statusCode()).isEqualTo(409);
            assertThat(channel.offset()).isZero();
            assertThat(channel.reserveDelivery()).isNull();
            assertThat(channel.reminders()).filteredOn(r -> r.id().equals(previousReminder.id()))
                .extracting(OwnerChannel.Reminder::status).containsExactly("cancelled");
            channel.receive(new OwnerChannel.Incoming(9, 100, 100, null, "/bind " + firstCode, true));
            assertThat(channel.owner()).isNull();
            var code = channel.newBinding().code();
            channel.receive(new OwnerChannel.Incoming(10, 200, 200, null, "/bind " + code, true));
            channel.receive(new OwnerChannel.Incoming(11, 200, 200, null, "New message", true));
            channel.receive(new OwnerChannel.Incoming(12, 100, 100, null, "Old chat must be ignored", true));
            assertThat(store.messages(project.id(), project.personalSessionId())).extracting(KernelModels.Message::text)
                .containsExactly("Old message", "New message");
        }
        try (var restarted = start()) {
            var channel = restarted.getBean(OwnerChannel.class);
            assertThat(channel.bot().id()).isEqualTo(789012L);
            assertThat(channel.owner()).isEqualTo(new OwnerChannel.Owner(200, 200));
        }
    }

    @Test
    void replacementRemainsAvailableWhenTheSavedBotHasARevokedToken() throws Exception {
        try (var app = start()) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
        }
        refuseDelivery.set(true);
        try (var app = start()) {
            var status = JSON.readTree(request(app, "GET", "", null).body());
            assertThat(status.path("configured").asBoolean()).isFalse();
            assertThat(status.path("botUsername").asString()).isEqualTo("FixtureBot");
            refuseDelivery.set(false);
            assertThat(preview(app, OTHER).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void refusesToSwitchDuringAnInFlightSendAndRetainsConfirmationForRetry() throws Exception {
        try (var app = start()) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
            var id = JSON.readTree(preview(app, OTHER).body()).path("confirmationId").asString();
            var channel = app.getBean(OwnerChannel.class);
            var latch = new CountDownLatch(1);
            pendingSend.set(latch);
            try {
                channel.receive(new OwnerChannel.Incoming(10, 100, 100, null, "/bind " + channel.newBinding().code(), true));
                org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sends.get() > 0);
                assertThat(confirm(app, id).body()).contains("telegram_replacement_busy");
                assertThat(otherPolls.get()).isZero();
                assertThat(channel.owner()).isEqualTo(new OwnerChannel.Owner(100, 100));
            } finally { latch.countDown(); }
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sent.get() != null);
            assertThat(confirm(app, id).statusCode()).isEqualTo(200);
        }
    }

    private HttpResponse<String> preview(ConfigurableApplicationContext app, String token) throws Exception {
        return request(app, "POST", "/replacement", JSON.writeValueAsString(java.util.Map.of("token", token)));
    }

    private HttpResponse<String> confirm(ConfigurableApplicationContext app, String id) throws Exception {
        return request(app, "POST", "/replacement/confirm", JSON.writeValueAsString(java.util.Map.of("confirmationId", id)));
    }

    @Test
    void retainsHostManagedSettingsAndRejectsLegacyRebindingToAnUnknownBot() throws Exception {
        try (var app = start()) {
            var channel = app.getBean(OwnerChannel.class);
            var binding = channel.newBinding();
            channel.receive(new OwnerChannel.Incoming(10, 100, 101, null, "/bind " + binding.code(), true));
            assertThat(configure(app, OTHER).statusCode()).isEqualTo(409);
        }
        var file = Files.writeString(data.resolve("host-token"), "789012:revoked");
        int attempts = validations.get();
        try (var invalid = start("--HARNESS_TELEGRAM_TOKEN_FILE=" + file)) {
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> validations.get() > attempts);
            assertThat(invalid.getBean(OwnerChannel.class).bot()).isNull();
            assertThat(sends.get()).isZero();
        }
        Files.writeString(file, TOKEN);
        try (var hosted = start("--HARNESS_TELEGRAM_TOKEN_FILE=" + file, "--HARNESS_TELEGRAM_RUN_TURNS=false")) {
            assertThat(configure(hosted, OTHER).statusCode()).isEqualTo(409);
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sent.get() != null);
            var status = JSON.readTree(request(hosted, "GET", "", null).body());
            assertThat(status.path("managedExternally").asBoolean()).isTrue();
            assertThat(status.path("configured").asBoolean()).isTrue();
            assertThat(status.path("modelReplies").asBoolean()).isFalse();
        }
        try (var manual = start()) {
            assertThat(configure(manual, OTHER).statusCode()).isEqualTo(409);
            assertThat(configure(manual, TOKEN).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void answersOwnerThroughThePersonalModelAndRecordsTheSameConversation() throws Exception {
        try (var app = start("--HARNESS_DEMO_TURNS=true")) {
            var store = app.getBean(KernelStore.class);
            var project = store.openPersonal();
            var graph = store.snapshot(project.id()).graph();
            var agent = (ObjectNode) graph.agents().getFirst().deepCopy();
            agent.putObject("route").put("model", "demo").put("connectionId", "fixture");
            agent.putArray("permissions");
            store.saveGraph(project.id(), new KernelModels.SaveGraph("demo-personal-model", graph.revision(),
                graph.entryAgentId(), List.of(agent), List.of()));
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
            var code = JSON.readTree(request(app, "POST", "/bind", null).body()).path("code").stringValue();
            update.set("""
                [{"update_id":5,"message":{"chat":{"type":"private","id":101},"from":{"id":101},"text":"/bind %s"}},
                 {"update_id":6,"message":{"chat":{"type":"private","id":101},"from":{"id":101},"text":"Привет!"}}]
                """.formatted(code));
            org.awaitility.Awaitility.await().atMost(8, TimeUnit.SECONDS).until(() -> sends.get() >= 2 && sent.get() != null
                && sent.get().contains("Инструменты не выбраны."));
            assertThat(store.messages(project.id(), project.personalSessionId())).extracting(KernelModels.Message::text)
                .containsSubsequence("Привет!", "Инструменты не выбраны.");
        }
    }

    @Test
    void retriesAndRotatedCredentialsPreserveAnInFlightDelivery() throws Exception {
        try (var app = start()) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
            var channel = app.getBean(OwnerChannel.class);
            var latch = new CountDownLatch(1);
            pendingSend.set(latch);
            try {
                var code = channel.newBinding().code();
                channel.receive(new OwnerChannel.Incoming(10, 100, 101, null, "/bind " + code, true));
                org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sends.get() > 0);
                assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
                assertThat(configure(app, "123456:renewed").statusCode()).isEqualTo(200);
            } finally { latch.countDown(); }
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() ->
                app.getBean(KernelStore.class).database().read(c -> "sent".equals(KernelDatabase.one(c,
                    "SELECT state FROM telegram_outbox WHERE source_key='tg:10'", row -> row.getString(1)))));
            assertThat(sends.get()).isEqualTo(1);
        }
    }

    @Test
    void retriesAnUnauthenticatedDeliveryAfterRevalidatingTheBot() throws Exception {
        try (var app = start()) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(200);
            refuseDelivery.set(true);
            var channel = app.getBean(OwnerChannel.class);
            var code = channel.newBinding().code();
            channel.receive(new OwnerChannel.Incoming(10, 100, 101, null, "/bind " + code, true));
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> sends.get() > 0);
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> validations.get() >= 2);
            assertThat(sent.get()).isNull();
            refuseDelivery.set(false);
            org.awaitility.Awaitility.await().atMost(6, TimeUnit.SECONDS).until(() -> sent.get() != null);
            assertThat(sent.get()).contains("Привязка подтверждена");
        }
    }

    @Test
    void refusesToSaveASecretWithoutTheProfileKey() throws Exception {
        try (var app = start("--HARNESS_LLM_STORAGE_KEY=")) {
            assertThat(configure(app, TOKEN).statusCode()).isEqualTo(503);
            assertThat(JSON.readTree(request(app, "GET", "", null).body()).path("configured").asBoolean()).isFalse();
            assertThat(polls.get()).isZero();
        }
    }
}
