package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import dev.graphharness.turn.TurnLoop;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.InstantSource;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "harness.api.token=calendar-scenario-only", "HARNESS_TELEGRAM_TOKEN_FILE=",
    "HARNESS_GOOGLE_CALENDAR_CREDENTIALS_FILE="
})
@Import(PersonalTurnToolsTest.CalendarFixture.class)
@DirtiesContext
class CalendarScenariosTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String ZONE = "Europe/Moscow";
    private static final Instant START = Instant.parse("2099-12-07T05:30:00Z");
    @TempDir static Path profile;

    @Autowired KernelStore store;
    @Autowired List<AgentCapability> capabilities;
    @Autowired OwnerChannel channel;
    @Autowired CalendarDrafts drafts;
    @Autowired PersonalTurnToolsTest.CalendarTransport calendar;
    @Autowired TelegramRuntime telegram;
    @Autowired Receiver receiver;
    @Autowired AtomicReference<Instant> scenarioTime;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> profile.resolve("kernel.sqlite").toString());
        registry.add("HARNESS_LLM_STORAGE_FILE", () -> profile.resolve("vault.enc").toString());
        registry.add("HARNESS_LLM_STORAGE_KEY", () -> Base64.getUrlEncoder().encodeToString(new byte[32]));
    }

    @AfterAll
    static void stopDeliveryBeforeDeletingProfile(@Autowired TelegramRuntime runtime) {
        runtime.close();
    }

    @Test
    @EnabledIfSystemProperty(named = "harness.test.liveItisSchedule", matches = "true")
    void readsThePublishedClassThroughThePersonalAgentTool() {
        var person = configure("personal_schedule");
        var slot = invoke(person, "class", "Какая ближайшая пара для выбранной группы?",
            "schedule_next", Map.of("after", System.getProperty("harness.test.scheduleAfter")));
        assertThat(slot.path("text").asString()).contains(System.getProperty("harness.test.expectedClass"));
        assertThat(slot.path("startsAt").asString()).isEqualTo(System.getProperty("harness.test.expectedStart"));
        assertThat(slot.path("endsAt").asString()).isEqualTo(System.getProperty("harness.test.expectedEnd"));
        assertThat(slot.path("zone").asString()).isEqualTo(System.getenv("HARNESS_SCHEDULE_ZONE"));
    }

    @Test
    void confirmsASlotAndDeliversTheMatchingReminderToTheLoopbackBot() {
        var person = configure("personal_calendar_read", "personal_calendar_propose", "personal_reminders");
        scenarioTime.set(START.minusSeconds(3600));
        telegram.configure("120045:scenario-only");
        channel.receive(new OwnerChannel.Incoming(10, 17001, 17001, null, "/bind " + channel.newBinding().code(), true));

        var slot = invoke(person, "slot", "Найди полчаса с 08:30 МСК.", "calendar_free_slot",
            Map.of("from", START.toString(), "until", START.plusSeconds(5400).toString(), "zone", ZONE, "durationMinutes", 30));
        assertThat(slot.path("startsAt").asString()).isEqualTo(START.toString());
        var draft = invoke(person, "draft", "Предложи встречу в найденном окне.", "calendar_propose_event",
            Map.of("summary", "Demo review", "startsAt", slot.path("startsAt").asString(),
                "endsAt", slot.path("endsAt").asString(), "zone", ZONE));
        assertThat(draft.path("state").asString()).isEqualTo("waiting_for_owner");
        assertThat(calendar.posts.get()).isZero();

        var event = drafts.confirm(draft.path("id").asString(), person.personalSessionId());
        assertThat(drafts.confirm(draft.path("id").asString(), person.personalSessionId())).isEqualTo(event);
        assertThat(calendar.posts.get()).isEqualTo(1);
        assertThat(event.start()).isEqualTo("2099-12-07T08:30:00+03:00");

        var due = Instant.parse(event.start()).minusSeconds(10 * 60);
        var reminder = invoke(person, "remind", "Напомни о встрече за десять минут.", "reminder_create",
            Map.of("text", event.summary(), "localTime", LocalDateTime.ofInstant(due, ZoneId.of(ZONE)).toString(), "zone", ZONE));
        assertThat(reminder.path("scheduledAt").asString()).isEqualTo(due.toString());
        assertThat(reminder.path("status").asString()).isEqualTo("scheduled");
        var followUpDue = Instant.parse(event.end());
        var followUp = invoke(person, "follow-up", "Напомни подвести итог в конце встречи.", "reminder_create",
            Map.of("text", "Demo recap", "localTime", LocalDateTime.ofInstant(followUpDue, ZoneId.of(ZONE)).toString(), "zone", ZONE));
        assertThat(followUp.path("scheduledAt").asString()).isEqualTo(followUpDue.toString());
        assertThat(demoMessages()).isEmpty();
        scenarioTime.set(due);

        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(channel.reminders())
            .extracting(OwnerChannel.Reminder::status).containsExactlyInAnyOrder("delivered", "scheduled"));
        assertThat(demoMessages()).containsExactly("Demo review");
        scenarioTime.set(followUpDue);
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(channel.reminders())
            .extracting(OwnerChannel.Reminder::status).containsExactly("delivered", "delivered"));
        assertThat(demoMessages()).containsExactly("Demo review", "Demo recap");
        assertThat(channel.reserveDelivery()).isNull();
        assertThat(store.events(person.id(), null).events()).extracting(KernelModels.Event::type)
            .containsSubsequence("calendar.event_proposed", "calendar.event_created", "reminder.scheduled", "reminder.queued", "reminder.delivered");
    }

    private List<String> demoMessages() {
        return receiver.messages.stream().filter(m -> m.path("text").asString().startsWith("Demo "))
            .peek(m -> assertThat(m.path("chat_id").asLong()).isEqualTo(17001))
            .map(m -> m.path("text").asString()).toList();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "HARNESS_FILES_TEST", matches = "1")
    void repositoryAgentReadsItsCalendarBriefSkillAndCannotInspectTheOwnersCalendar() {
        var project = ManagedProject.create(store, profile.resolve("projects"), "Demo calendar brief", UUID.randomUUID());
        var docs = new ProjectDocuments(project);
        var base = docs.list();
        var context = docs.save(new ProjectDocuments.Edit(null, base.revision(), base.branch(), "Use the owner's approved brief."));
        String skill = """
            ---
            name: calendar-brief
            description: Prepare a meeting brief for the project
            ---
            Record only the time the owner explicitly shared with this project.
            """;
        var installed = docs.save(new ProjectDocuments.Edit("calendar-brief", context.revision(), context.branch(), skill));
        var agent = JSON.createObjectNode().put("id", "scribe").put("name", "Meeting scribe");
        agent.putObject("route").put("model", "scripted").put("connectionId", "fixture");
        agent.putArray("permissions").add("file_read").add("personal_calendar_read");
        agent.putArray("skillRefs").add("calendar-brief");
        store.saveGraph(project.id(), new KernelModels.SaveGraph("scribe-profile", 0L, "scribe", List.of(agent), List.of()));
        var run = store.startRun(project.id(), new KernelModels.StartRun("brief-run", "Подготовить заметку ко встрече.", List.of(), null));
        assertThat(run.gitBase()).isEqualTo(installed.revision());
        var calls = new AtomicInteger();
        var turns = new SessionTurns(store, request -> {
            assertThat(request.tools()).extracting(TurnLoop.Tool::name).contains("file_read").doesNotContain("calendar_events");
            TurnLoop.Call call;
            if (calls.getAndIncrement() == 0) {
                call = new TurnLoop.Call("read-brief", "file_read", Map.of("path", "AGENTS.md"));
            } else {
                var files = JSON.readTree(request.messages().getLast().content());
                assertThat(files.path("skills").get(0).path("text").asString()).isEqualTo(skill);
                call = new TurnLoop.Call("not-granted", "calendar_events", Map.of(
                    "from", START.toString(), "until", START.plusSeconds(1800).toString(), "zone", ZONE));
            }
            return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("", List.of(call), null),
                TurnLoop.Telemetry.unknown());
        }, capabilities);
        int reads = calendar.reads.get();
        var outcome = turns.execute(project.id(), run.entrySessionId(), new SessionTurns.Input("read-brief", "Прочитай проектные инструкции."));
        assertThat(calls).hasValue(2);
        assertThat(outcome.state()).isEqualTo("permission_denied");
        assertThat(calendar.reads).hasValue(reads);
    }

    private KernelModels.Project configure(String... grants) {
        var person = store.openPersonal();
        var graph = store.snapshot(person.id()).graph();
        var agent = (ObjectNode) graph.agents().getFirst().deepCopy();
        agent.putObject("route").put("model", "scripted").put("connectionId", "fixture");
        var permissions = agent.putArray("permissions");
        for (String grant : grants) permissions.add(grant);
        store.saveGraph(person.id(), new KernelModels.SaveGraph("profile-" + graph.revision(), graph.revision(),
            graph.entryAgentId(), List.of(agent), List.of()));
        return person;
    }

    private JsonNode invoke(KernelModels.Project person, String id, String prompt, String tool, Map<String, Object> args) {
        var result = new AtomicReference<JsonNode>();
        var requests = new AtomicInteger();
        var turns = new SessionTurns(store, request -> {
            if (requests.getAndIncrement() == 0) {
                assertThat(request.tools()).extracting(TurnLoop.Tool::name).contains(tool);
                return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("",
                    List.of(new TurnLoop.Call(id, tool, args)), null), TurnLoop.Telemetry.unknown());
            }
            var last = request.messages().getLast();
            assertThat(last.callId()).isEqualTo(id);
            result.set(JSON.readTree(last.content()));
            return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("Готово", List.of(), null),
                TurnLoop.Telemetry.unknown());
        }, capabilities);
        var outcome = turns.execute(person.id(), person.personalSessionId(), new SessionTurns.Input("turn-" + id, prompt));
        assertThat(outcome.state()).isEqualTo("completed");
        assertThat(requests).hasValue(2);
        assertThat(result.get().has("code")).as("tool result %s", result.get()).isFalse();
        return result.get();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DemoChannels {
        @Bean AtomicReference<Instant> scenarioTime() { return new AtomicReference<>(START.minusSeconds(3600)); }
        @Bean @Primary OwnerChannel timedChannel(KernelStore store, KernelRouting routing, MemoryStore memory,
                                                AcceptanceStore acceptance, CommandGate gate, AtomicReference<Instant> scenarioTime) {
            InstantSource time = scenarioTime::get;
            return new OwnerChannel(store, routing, memory, acceptance, gate, time.withZone(ZoneOffset.UTC));
        }
        @Bean Receiver receiver() throws IOException { return new Receiver(); }
        @Bean @Primary TelegramApi.Factory localBot(Receiver receiver) {
            return new TelegramApi.Factory() {
                @Override TelegramApi open(String token) { return new TelegramApi(receiver.address(), token); }
            };
        }
    }

    static final class Receiver implements AutoCloseable {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final ConcurrentLinkedQueue<JsonNode> messages = new ConcurrentLinkedQueue<>();

        Receiver() throws IOException {
            server.createContext("/bot120045:scenario-only/", exchange -> {
                try (exchange) {
                    var path = exchange.getRequestURI().getPath();
                    Object result = switch (path.substring(path.lastIndexOf('/') + 1)) {
                        case "getMe" -> Map.of("id", 120045, "is_bot", true, "username", "DemoBot");
                        case "getUpdates" -> {
                            try { Thread.sleep(25); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                            yield List.of();
                        }
                        case "sendMessage" -> {
                            messages.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                            yield Map.of("message_id", messages.size());
                        }
                        default -> throw new IOException("Unexpected Telegram method");
                    };
                    byte[] body = JSON.writeValueAsString(Map.of("ok", true, "result", result)).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        URI address() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
        @Override public void close() { server.stop(0); }
    }
}
