package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.graphharness.HarnessApplication;
import dev.graphharness.turn.TurnLoop.Scope;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class CalendarConnectionTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String CREDENTIALS = """
        {"clientId":"local-test-client","clientSecret":"fixture-private-secret","refreshToken":"fixture-refresh-token"}
        """;
    @TempDir Path data;

    private static final String FROM = "2099-12-07T08:30:00Z";
    private static final String UNTIL = "2099-12-07T09:00:00Z";
    private static final String FREE = """
        {"from":"2099-12-07T08:30:00Z","until":"2099-12-07T09:00:00Z","zone":"UTC","durationMinutes":30}
        """;
    private HttpServer server;
    private final AtomicInteger writes = new AtomicInteger();
    private final List<String> reads = new CopyOnWriteArrayList<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeEndpoint {
        @Bean @Primary
        GoogleCalendarHttp localGoogle(@Value("${test.google.host}") String host,
                                      @Value("${HARNESS_GOOGLE_CALENDAR_CREDENTIALS_FILE}") String file) {
            return new GoogleCalendarHttp(file, host, URI.create(host + "/token"));
        }
    }

    @BeforeEach
    void startProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var events = new HashMap<String, String>();
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String payload = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                var authorization = exchange.getRequestHeaders().getFirst("Authorization");
                int code = 200;
                String response;
                if (path.equals("/token")) {
                    String account;
                    if (payload.contains("refresh_token=fixture-refresh-token")) account = "first";
                    else if (payload.contains("refresh_token=second-refresh-token")) account = "second";
                    else if (payload.contains("refresh_token=example-refresh")) account = "external";
                    else account = null;
                    if (account == null) code = 400;
                    response = JSON.writeValueAsString(Map.of("access_token", "fixture-" + account));
                } else if (path.equals("/freeBusy")) {
                    String target = JSON.readTree(payload).path("items").get(0).path("id").asString();
                    reads.add(authorization + "/" + target);
                    response = JSON.writeValueAsString(Map.of("calendars",
                        Map.of(target, Map.of("busy", List.of()))));
                } else if (path.startsWith("/calendars/primary/events/") && exchange.getRequestMethod().equals("GET")) {
                    response = events.get(authorization + "/" + path.substring(path.lastIndexOf('/') + 1));
                    if (response == null) { code = 404; response = "{}"; }
                } else if (path.equals("/calendars/primary/events") && exchange.getRequestMethod().equals("POST")) {
                    writes.incrementAndGet();
                    response = payload;
                    events.put(authorization + "/" + JSON.readTree(payload).path("id").asString(), response);
                } else {
                    code = 400;
                    response = "{}";
                }
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopProvider() { server.stop(0); }

    private ConfigurableApplicationContext start(String external, String id) {
        return new SpringApplicationBuilder(HarnessApplication.class, FakeEndpoint.class).run("--server.port=0",
            "--test.google.host=http://127.0.0.1:" + server.getAddress().getPort(),
            "--harness.api.token=local-test", "--HARNESS_TELEGRAM_TOKEN_FILE=",
            "--HARNESS_KERNEL_DB_FILE=" + data.resolve("kernel.sqlite"),
            "--HARNESS_LLM_STORAGE_FILE=" + data.resolve("vault.enc"),
            "--HARNESS_LLM_STORAGE_KEY=" + Base64.getUrlEncoder().encodeToString(new byte[32]),
            "--HARNESS_GOOGLE_CALENDAR_CREDENTIALS_FILE=" + external, "--HARNESS_GOOGLE_CALENDAR_ID=" + id);
    }

    private HttpResponse<String> request(ConfigurableApplicationContext app, String method, String path,
                                         String body, boolean authenticated) throws Exception {
        var port = app.getEnvironment().getRequiredProperty("local.server.port");
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/personal/calendar" + path))
            .header("Content-Type", "application/json");
        if (authenticated) builder.header("Authorization", "Bearer local-test");
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static void status(HttpResponse<String> response, boolean connected, boolean external) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree("""
            {"connected":%b,"managedExternally":%b}
            """.formatted(connected, external)));
    }

    @Test
    void onlyOwnerMayConnectAndOnlyEncryptedCredentialsSurviveRestart() throws Exception {
        try (var app = start("", "")) {
            assertThat(request(app, "GET", "/connection", null, false).statusCode()).isEqualTo(401);
            assertThat(request(app, "PUT", "/connection", CREDENTIALS, false).statusCode()).isEqualTo(401);
            status(request(app, "GET", "/connection", null, true), false, false);
            var invalid = request(app, "PUT", "/connection", CREDENTIALS.replace("fixture-refresh-token", ""), true);
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(invalid.body()).doesNotContain("fixture-private-secret");
            status(request(app, "PUT", "/connection", CREDENTIALS, true), true, false);
            var telegram = app.getBean(TelegramTokenCipher.class);
            var sealed = app.getBean(KernelStore.class).database().read(conn -> KernelDatabase.one(conn,
                "SELECT sealed_credentials FROM owner_calendar_connection", row -> row.getBytes(1)));
            assertThatThrownBy(() -> telegram.openTelegramToken(sealed)).isInstanceOf(GeneralSecurityException.class);
        }
        try (var files = Files.list(data)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
                    .doesNotContain("fixture-private-secret", "fixture-refresh-token");
            }
        }
        try (var reopened = start("", "")) {
            status(request(reopened, "GET", "/connection", null, true), true, false);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void hidesMalformedCredentialInputFromErrorsAndLogs(CapturedOutput output) throws Exception {
        try (var app = start("", "")) {
            var result = request(app, "PUT", "/connection", "{\"clientId\":privateMalformedCredential}", true);
            assertThat(result.statusCode()).isEqualTo(400);
            assertThat(result.body()).doesNotContain("privateMalformedCredential");
            assertThat(output.getAll()).doesNotContain("privateMalformedCredential");
        }
    }

    @Test
    void externalConfigurationKeepsItsCalendarAndCannotBeOverwritten() throws Exception {
        var file = data.resolve("external.json");
        Files.writeString(file, """
            {"client_id":"test-client","client_secret":"example-secret","refresh_token":"example-refresh"}
            """);
        try (var app = start(file.toString(), "team-calendar")) {
            status(request(app, "GET", "/connection", null, true), true, true);
            assertThat(request(app, "PUT", "/connection", CREDENTIALS, true).statusCode()).isEqualTo(409);
            assertThat(request(app, "POST", "/free", FREE, true).statusCode()).isEqualTo(200);
            assertThat(reads).containsExactly("Bearer fixture-external/team-calendar");
        }
    }

    @Test
    void reconnectInvalidatesDraftAndRestartSupportsFreeSlotAndConcurrentConfirmations() throws Exception {
        String draftPath = "/proposals/after-reconnect/confirm";
        try (var app = start("", "old-target")) {
            status(request(app, "PUT", "/connection", CREDENTIALS, true), true, false);
            free(app);
            var store = app.getBean(KernelStore.class);
            var owner = store.openPersonal();
            var graph = store.snapshot(owner.id()).graph();
            var agent = (ObjectNode) graph.agents().getFirst().deepCopy();
            agent.putArray("permissions").add("personal_calendar_propose");
            store.saveGraph(owner.id(), new KernelModels.SaveGraph("grant", graph.revision(), graph.entryAgentId(),
                List.of(agent), List.of()));
            var scope = new Scope(owner.id(), null, graph.entryAgentId(), owner.personalSessionId(), null);
            var drafts = app.getBean(CalendarDrafts.class);
            drafts.propose(scope, "before-reconnect", "Old draft", FROM, UNTIL, "UTC");
            status(request(app, "PUT", "/connection", CREDENTIALS.replace("fixture-refresh-token", "second-refresh-token"),
                true), true, false);
            var stale = request(app, "POST", "/proposals/before-reconnect/confirm", null, true);
            assertThat(stale.statusCode()).isEqualTo(409);
            assertThat(JSON.readTree(stale.body()).path("code").asString()).isEqualTo("calendar_proposal_stale");
            assertThat(writes).hasValue(0);
            free(app);
            drafts.propose(scope, "after-reconnect", "New draft", FROM, UNTIL, "UTC");
        }
        try (var reopened = start("", "different-external-id"); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            free(reopened);
            var first = executor.submit(() -> request(reopened, "POST", draftPath, null, true));
            var second = executor.submit(() -> request(reopened, "POST", draftPath, null, true));
            var created = first.get();
            assertThat(created.statusCode()).isEqualTo(200);
            var repeated = second.get();
            assertThat(repeated.statusCode()).isEqualTo(200);
            assertThat(repeated.body()).isEqualTo(created.body());
            assertThat(JSON.readTree(created.body()).path("summary").asString()).isEqualTo("New draft");
            assertThat(writes).hasValue(1);
            assertThat(reads).containsExactly("Bearer fixture-first/primary", "Bearer fixture-second/primary",
                "Bearer fixture-second/primary", "Bearer fixture-second/primary");
        }
    }

    private void free(ConfigurableApplicationContext app) throws Exception {
        var slot = request(app, "POST", "/free", FREE, true);
        assertThat(slot.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(slot.body()).path("startsAt").asString()).isEqualTo(FROM);
    }
}
