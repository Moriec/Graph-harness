package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import dev.graphharness.turn.TurnLoop.Call;
import dev.graphharness.turn.TurnLoop.Message;
import dev.graphharness.turn.TurnLoop.Reply;
import dev.graphharness.turn.TurnLoop.Request;
import dev.graphharness.turn.TurnLoop.Telemetry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=personal-turn-test-only")
class PersonalTurnToolsTest {
    private static final String TOKEN = "personal-turn-test-only";
    private static final String PRIVATE_EVENT = "Fixture private health appointment";
    private static final String ZONE = "Europe/Moscow";
    private static final String START = "2099-12-07T05:30:00Z";
    private static final String END = "2099-12-07T06:00:00Z";
    private static final Map<String, Object> WINDOW = Map.of("from", START, "until", END, "zone", ZONE);
    private static final JsonMapper JSON = new JsonMapper();

    @TempDir static Path data;
    @LocalServerPort private int port;
    @Autowired private KernelStore store;
    @Autowired private MemoryStore memory;
    @Autowired private CalendarConnection calendar;
    @Autowired private CalendarCredentialCipher calendarCipher;
    @Autowired private CalendarTransport transport;
    @Autowired private OwnerChannel channel;
    @Autowired private List<AgentCapability> capabilities;
    @MockitoBean private ScheduleLookup schedule;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("personal-tools.sqlite").toString());
    }

    @Test
    void memoryProposalUsesTheUserMessageThatStartedThisTurn() {
        var personal = store.openPersonal();
        var session = personal.personalSessionId();
        configure(personal, "memory_propose");
        var prompt = new SessionTurns.Input("remember-decision", "Remember our cover colour");
        var turns = new SessionTurns(store, request -> {
            if ("user".equals(request.messages().getLast().role())) {
                assertThat(request.tools()).singleElement().satisfies(tool ->
                    assertThat(tool.inputSchema().get("required")).isEqualTo(List.of("kind", "text")));
                store.appendMessage(personal.id(), session,
                    new KernelModels.AppendMessage("later-message", "user", "A different message"));
                return reply(request, new Call("cover-colour", "memory_propose",
                    Map.of("kind", "decision", "text", "Use an amber cover")));
            }
            return new Reply(request.requestId(), Message.assistant("Proposed", List.of(), null), Telemetry.unknown());
        }, capabilities);
        assertThat(turns.execute(personal.id(), session, prompt).state()).isEqualTo("completed");
        assertThat(turns.execute(personal.id(), session, prompt).state()).isEqualTo("completed");
        var original = store.messages(personal.id(), session).stream()
            .filter(message -> prompt.text().equals(message.text())).findFirst().orElseThrow();
        assertThat(memory.pending(personal.id(), session)).filteredOn(p -> p.text().equals("Use an amber cover"))
            .singleElement().satisfies(p -> assertThat(p.messageId()).isEqualTo(original.id()));
    }

    @Test
    void agentSearchesForTheExactFindingAndOnlyTheOwnerCanForgetIt() throws Exception {
        var personal = store.openPersonal();
        String project = personal.id();
        String session = store.openPersonalSession(project, new KernelModels.OpenPersonalSession("forget-conversation")).id();
        var index = new MemoryStore(store, new MemoryEmbedder() {
            public String model() { return "forget-test"; }
            public float[] embed(String text, boolean query) { return new float[]{1, 0}; }
        });
        var source = store.appendMessage(project, session, new KernelModels.AppendMessage("cover", "user", "Amber cover"));
        var saved = index.propose(project, session,
            new MemoryStore.Propose("cover-save", source.id(), "decision", "Use an amber cover", null));
        index.confirm(project, session, saved.id(), true);
        var tools = List.<AgentCapability>of(new MemoryTools(index));
        for (String grant : List.of("memory_search", "memory_propose")) {
            configure(personal, grant);
            var denied = new SessionTurns(store, request -> {
                assertThat(request.tools()).extracting(tool -> tool.name()).doesNotContain("memory_propose_forget");
                return reply(request, new Call("forged-" + grant, "memory_propose_forget", Map.of("findingId", saved.id())));
            }, tools);
            assertThat(denied.execute(project, session, input("forget-denied-" + grant)).state()).isEqualTo("permission_denied");
        }
        configure(personal, "memory_search", "memory_propose");
        var calls = new AtomicInteger();
        var turns = new SessionTurns(store, request -> {
            var last = request.messages().getLast();
            return switch (calls.getAndIncrement()) {
                case 0 -> reply(request, new Call("find-cover", "memory_search", Map.of("query", "cover colour")));
                case 1 -> {
                    var finding = JSON.readTree(last.content()).get(0).path("finding");
                    assertThat(finding.path("text").asString()).isEqualTo(saved.text());
                    yield reply(request, new Call("forget-cover", "memory_propose_forget", Map.of("findingId", finding.path("id").asString())));
                }
                default -> {
                    assertThat(JSON.readTree(last.content()).path("state").asString()).isEqualTo("waiting_for_owner");
                    yield new Reply(request.requestId(), Message.assistant("Please confirm", List.of(), null), Telemetry.unknown());
                }
            };
        }, tools);
        var prompt = new SessionTurns.Input("forget-cover-turn", "Forget the cover colour");
        assertThat(turns.execute(project, session, prompt).state()).isEqualTo("completed");
        String proposalId = index.pending(project, session).getFirst().id();
        assertThat(index.review(project, session, proposalId).messageId()).isEqualTo(store.messages(project, session).stream()
            .filter(m -> m.text().equals(prompt.text())).findFirst().orElseThrow().id());
        var confirm = new SessionTurns(store, request -> reply(request,
            new Call("forged-confirm", "memory_forget", Map.of("id", proposalId))), tools);
        assertThat(confirm.execute(project, session, input("agent-forget")).state()).isEqualTo("permission_denied");
        var endpoint = URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/projects/" + project
            + "/sessions/" + session + "/memory/proposals/" + proposalId + "/forget");
        try (var client = HttpClient.newHttpClient()) {
            var owner = HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"confirmed\":true}"));
            assertThat(client.send(owner.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            assertThat(index.saved(project, session)).hasSize(1);
            owner.header("Authorization", "Bearer " + TOKEN);
            assertThat(client.send(owner.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
            assertThat(index.saved(project, session)).isEmpty();
        }
    }

    @Test
    void personalSessionUsesTheScopedScheduleToolInTheCommonTurn() {
        var personal = store.openPersonal();
        configure(personal, "personal_schedule");
        int existing = store.messages(personal.id(), personal.personalSessionId()).size();
        var after = Instant.parse("2026-12-06T09:00:00Z");
        when(schedule.next(after)).thenReturn(new SpreadsheetSchedule.ClassSlot("Лабораторная · ауд. 101",
            ZonedDateTime.parse("2026-12-07T08:30:00+03:00[Europe/Moscow]"),
            ZonedDateTime.parse("2026-12-07T10:00:00+03:00[Europe/Moscow]")));

        var requests = new AtomicInteger();
        var turns = new SessionTurns(store, request -> {
            assertThat(request.scope().sessionId()).isEqualTo(personal.personalSessionId());
            if (requests.getAndIncrement() == 0) {
                assertThat(request.tools()).extracting(tool -> tool.name()).containsExactly("schedule_next");
                return reply(request, new Call("schedule-test", "schedule_next", Map.of("after", after.toString())));
            }
            assertThat(request.messages().getLast().content())
                .contains("Лабораторная", "2026-12-07T08:30:00+03:00", "Europe/Moscow");
            return new Reply(request.requestId(), Message.assistant("7 декабря в 08:30 МСК", List.of(), null),
                Telemetry.unknown());
        }, capabilities);
        var outcome = turns.execute(personal.id(), personal.personalSessionId(),
            new SessionTurns.Input("schedule-turn", "Когда ближайшая пара?"));
        assertThat(outcome.state()).isEqualTo("completed");
        assertThat(requests).hasValue(2);
        assertThat(store.messages(personal.id(), personal.personalSessionId())).hasSize(existing + 2);
    }

    @Test
    void calendarNeedsSeparatePrivateReadAccessAndTheOwnersExactConfirmation() throws Exception {
        var personal = store.openPersonal();
        int previousEvents = transport.created.size();
        int previousPosts = transport.posts.get();
        configure(personal, "personal_calendar_propose");
        var denied = new SessionTurns(store, request -> {
            assertThat(request.tools()).extracting(tool -> tool.name()).containsExactly("calendar_propose_event");
            return reply(request, new Call("without-read", "calendar_events", WINDOW));
        }, capabilities);
        assertThat(denied.execute(personal.id(), personal.personalSessionId(), input("no-calendar-read")).state())
            .isEqualTo("permission_denied");

        configure(personal, "personal_calendar_read", "personal_calendar_propose");
        var result = runTools(personal, "calendar-turn", new Call("events", "calendar_events", WINDOW),
            new Call("free", "calendar_free_slot", Map.of(
                "from", START, "until", END, "zone", ZONE, "durationMinutes", 30)),
            proposal("event-plan", "Exact owner event"));
        assertThat(result).hasSize(3);
        assertThat(result.get(0)).contains(PRIVATE_EVENT);
        assertThat(result.get(1)).contains(START, END, ZONE);
        var draft = JSON.readTree(result.get(2));
        String id = draft.path("id").asString();
        assertThat(draft.path("state").asString()).isEqualTo("waiting_for_owner");
        assertThat(draft.path("startsAt").asString()).isEqualTo("2099-12-07T08:30:00+03:00");
        assertThat(draft.path("endsAt").asString()).isEqualTo("2099-12-07T09:00:00+03:00");
        assertThat(transport.created).hasSize(previousEvents);

        var forged = new SessionTurns(store, request -> reply(request, new Call("forged-confirm", "calendar_confirm_event",
            Map.of("id", id, "confirmed", true))), capabilities);
        assertThat(forged.execute(personal.id(), personal.personalSessionId(), input("model-confirms")).state())
            .isEqualTo("permission_denied");
        var withFlag = new SessionTurns(store, request -> reply(request, new Call("confirm-flag", "calendar_propose_event",
            Map.of("summary", "Forged", "startsAt", START, "endsAt", END, "zone", ZONE, "confirmed", true))), capabilities);
        assertThat(withFlag.execute(personal.id(), personal.personalSessionId(), input("model-flag")).state())
            .isEqualTo("tool_error");
        assertThat(transport.created).hasSize(previousEvents);

        try (var client = HttpClient.newHttpClient()) {
            var pending = ownerRequest(client, "GET", "/proposals", true);
            assertThat(pending.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(pending.body()).valueStream().map(item -> item.path("id").asString()))
                .contains(id);
            String confirmation = "/proposals/" + id + "/confirm";
            assertThat(ownerRequest(client, "POST", confirmation, false).statusCode()).isEqualTo(401);
            assertThat(transport.created).hasSize(previousEvents);

            var confirmed = ownerRequest(client, "POST", confirmation, true);
            assertThat(confirmed.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(confirmed.body()).path("summary").asString()).isEqualTo("Exact owner event");
            assertThat(ownerRequest(client, "POST", confirmation, true).body()).isEqualTo(confirmed.body());
            var reopened = new CalendarDrafts(new KernelStore(data.resolve("personal-tools.sqlite")), calendar);
            assertThat(reopened.confirm(id, null).id()).isEqualTo(JSON.readTree(confirmed.body()).path("id").asString());
        }
        assertThat(transport.created).hasSize(previousEvents + 1);
        assertThat(transport.posts).hasValue(previousPosts + 1);
    }

    @Test
    void permissionRevocationStopsTheToolAndFiltersEarlierPrivateRepliesFromTheGateway() {
        var personal = store.openPersonal();
        configure(personal);
        var ordinary = new SessionTurns(store, request -> new Reply(request.requestId(),
            Message.assistant("Ordinary context", List.of(), "opaque-thread-reference"), Telemetry.unknown()), capabilities);
        ordinary.execute(personal.id(), personal.personalSessionId(), input("ordinary-before-private"));
        configure(personal, "personal_calendar_read");
        assertThat(runTools(personal, "private-first", new Call("open-private", "calendar_events", WINDOW)))
            .singleElement().asString().contains(PRIVATE_EVENT);

        var earlier = new SessionTurns(store, request -> {
            assertThat(request.messages()).anySatisfy(message -> assertThat(message.content()).contains(PRIVATE_EVENT));
            assertThat(request.messages()).noneMatch(message -> "opaque-thread-reference".equals(message.continuationRef()));
            return new Reply(request.requestId(), Message.assistant("I see " + PRIVATE_EVENT, List.of(), "opaque-sensitive-reference"),
                Telemetry.unknown());
        }, capabilities);
        assertThat(earlier.execute(personal.id(), personal.personalSessionId(), input("private-paraphrase")).state())
            .isEqualTo("completed");
        configure(personal);
        var after = new SessionTurns(store, request -> {
            assertThat(request.tools()).isEmpty();
            assertThat(JSON.writeValueAsString(request.messages())).contains("Ordinary context")
                .doesNotContain(PRIVATE_EVENT, "opaque-thread-reference", "opaque-sensitive-reference");
            return new Reply(request.requestId(), Message.assistant("No access", List.of(), null), Telemetry.unknown());
        }, capabilities);
        assertThat(after.execute(personal.id(), personal.personalSessionId(), input("private-after-revoke")).text())
            .isEqualTo("No access");
        var following = new SessionTurns(store, request -> {
            assertThat(request.messages()).anySatisfy(message -> assertThat(message.text()).isEqualTo("No access"));
            return new Reply(request.requestId(), Message.assistant("Continued normally", List.of(), null),
                Telemetry.unknown());
        }, capabilities);
        assertThat(following.execute(personal.id(), personal.personalSessionId(), input("ordinary-after-revoke")).state())
            .isEqualTo("completed");
        assertThat(store.messages(personal.id(), personal.personalSessionId())).extracting(KernelModels.Message::text)
            .anySatisfy(answer -> assertThat(answer).contains(PRIVATE_EVENT));

        configure(personal, "personal_calendar_read");
        int reads = transport.reads.get();
        var during = new SessionTurns(store, request -> {
            assertThat(request.tools()).extracting(tool -> tool.name()).contains("calendar_events");
            configure(personal);
            return reply(request, new Call("revoked-during", "calendar_events", WINDOW));
        }, capabilities);
        assertThat(during.execute(personal.id(), personal.personalSessionId(), input("revoke-during-turn")).state())
            .isEqualTo("permission_denied");
        assertThat(transport.reads).hasValue(reads);
    }

    @Test
    void siblingChatKeepsItsOwnPrivateHistoryAndCalendarConfirmation() throws Exception {
        var personal = store.openPersonal();
        String session = store.openPersonalSession(personal.id(), new KernelModels.OpenPersonalSession("open-private")).id();
        configure(personal, "personal_calendar_read", "personal_calendar_propose");
        var result = runToolsInSession(personal, session, "sibling-private",
            new Call("sibling-events", "calendar_events", WINDOW), proposal("sibling-draft", "Sibling event"));
        String id = JSON.readTree(result.getLast()).path("id").asString();
        String confirmation = "/proposals/" + id + "/confirm";
        try (var client = HttpClient.newHttpClient()) {
            assertThat(ownerRequest(client, "GET", "/proposals?sessionId=" + session, true).body()).contains(id);
            assertThat(ownerRequest(client, "GET", "/proposals", true).body()).doesNotContain(id);
            assertThat(ownerRequest(client, "POST", confirmation, true).statusCode()).isEqualTo(404);
            assertThat(ownerRequest(client, "POST", confirmation + "?sessionId=" + session, false).statusCode()).isEqualTo(401);
            var confirmed = ownerRequest(client, "POST", confirmation + "?sessionId=" + session, true);
            assertThat(confirmed.statusCode()).isEqualTo(200);
            assertThat(confirmed.body()).contains("Sibling event");
        }
        configure(personal);
        var turns = new SessionTurns(store, request -> {
            assertThat(JSON.writeValueAsString(request.messages())).doesNotContain(PRIVATE_EVENT, "live-ref-sibling-private");
            return new Reply(request.requestId(), Message.assistant("No access", List.of(), null), Telemetry.unknown());
        }, capabilities);
        assertThat(turns.execute(personal.id(), session, input("after-revoke")).text()).isEqualTo("No access");
    }

    @Test
    void refusesToWriteWhenThePermissionIsRevokedAfterSlotLookup() {
        var personal = store.openPersonal();
        configure(personal, "personal_calendar_propose");
        String id = JSON.readTree(runTools(personal, "new-stale-plan", proposal("stale-proposal", "Stale event"))
            .getFirst()).path("id").asString();
        int posts = transport.posts.get();
        transport.afterAvailability.set(() -> configure(personal));
        var drafts = new CalendarDrafts(store, calendar);
        assertThatThrownBy(() -> drafts.confirm(id, null))
            .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("calendar_proposal_stale"));
        assertThat(transport.posts).hasValue(posts);
    }

    @Test
    void reportsAnUnavailableCalendarWhenTheJavaServiceHasNoCredentials() {
        var personal = store.openPersonal();
        configure(personal, "personal_calendar_propose");
        var google = new GoogleCalendarHttp("");
        try {
            var drafts = new CalendarDrafts(store, new CalendarConnection(store, calendarCipher,
                new OwnerCalendar("fixture-calendar", google::request), google));
            var scope = new dev.graphharness.turn.TurnLoop.Scope(personal.id(), null,
                store.snapshot(personal.id()).graph().entryAgentId(), personal.personalSessionId(), null);
            var proposed = drafts.propose(scope, "missing-oauth", "Unavailable fixture", START, END, ZONE);
            assertThatThrownBy(() -> drafts.confirm(proposed.id(), null)).isInstanceOfSatisfying(KernelProblem.class, problem -> {
                assertThat(problem.code).isEqualTo("calendar_unavailable");
                assertThat(problem.status.value()).isEqualTo(503);
            });
        } finally {
            google.close();
        }
    }

    @Test
    void repositoryAgentsCannotUsePersonalToolsEvenWhenTheirGraphNamesTheGrants() throws Exception {
        var repo = Files.createDirectory(data.resolve("repo"));
        KernelStoreTest.initGit(repo);
        var project = store.openProject(repo.toString());
        var agent = JSON.createObjectNode().put("id", "repo-agent").put("name", "Repository");
        agent.putObject("route").put("model", "scripted").put("connectionId", "fixture");
        agent.putArray("permissions").add("personal_schedule").add("personal_reminders")
            .add("personal_calendar_read").add("personal_calendar_propose");
        store.saveGraph(project.id(), new KernelModels.SaveGraph("repo-config", 0L, "repo-agent", List.of(agent), List.of()));
        var run = store.startRun(project.id(), new KernelModels.StartRun("repo-run", "Goal", List.of(), null));
        int reads = transport.reads.get();
        var turns = new SessionTurns(store, request -> {
            assertThat(request.tools()).isEmpty();
            return reply(request, new Call("repo-personal-call", "calendar_events", WINDOW));
        }, capabilities);
        assertThat(turns.execute(project.id(), run.entrySessionId(), input("repo-personal-attempt")).state())
            .isEqualTo("permission_denied");
        assertThat(transport.reads).hasValue(reads);
    }

    @Test
    void createsListsCancelsAndDeliversOnlyOneReminder() {
        var personal = store.openPersonal();
        configure(personal, "personal_reminders");
        var binding = channel.newBinding();
        channel.receive(new OwnerChannel.Incoming(1L, 100L, 101L, null, "/bind " + binding.code(), true));
        channel.sent(channel.reserveDelivery().id(), 41L);
        var keep = new Call("remind-keep", "reminder_create",
            Map.of("text", "Fixture reminder", "localTime", "2099-12-07T08:30", "zone", ZONE));
        var cancel = new Call("remind-cancel", "reminder_create",
            Map.of("text", "Cancelled fixture", "localTime", "2099-12-07T08:40", "zone", ZONE));
        var scheduled = runTools(personal, "reminder-schedule", keep, cancel);
        var reminder = JSON.readTree(scheduled.getFirst());
        assertThat(reminder.path("scheduledAt").asString()).isEqualTo(START);
        assertThat(reminder.path("zone").asString()).isEqualTo(ZONE);
        assertThat(reminder.path("channel").asString()).isEqualTo("telegram");
        String cancelled = JSON.readTree(scheduled.getLast()).path("id").asString();

        assertThat(runTools(personal, "reminder-manage", new Call("pending-reminders", "reminder_list", Map.of()),
            new Call("cancel-reminder", "reminder_cancel", Map.of("id", cancelled))))
            .satisfies(results -> {
                assertThat(results.getFirst()).contains("Fixture reminder", cancelled);
                assertThat(JSON.readTree(results.getLast()).path("status").asString()).isEqualTo("cancelled");
            });
        var replay = new SessionTurns(store, request -> { throw new AssertionError("Replayed gateway"); }, capabilities);
        assertThat(replay.execute(personal.id(), personal.personalSessionId(), input("reminder-schedule")).state())
            .isEqualTo("completed");
        // Advance the persisted due times without waiting or coupling the turn test to channel construction.
        var reopenedStore = new KernelStore(data.resolve("personal-tools.sqlite"));
        reopenedStore.database().write(connection -> {
            KernelDatabase.execute(connection, "UPDATE owner_reminders SET due_at = ? WHERE project_id = ? AND id IN (?, ?)",
                Instant.now().minusSeconds(1).toEpochMilli(), personal.id(), reminder.path("id").asString(), cancelled);
            return null;
        });
        channel.publishReminders();
        channel.publishReminders();
        var delivery = channel.reserveDelivery();
        assertThat(delivery.text()).isEqualTo("Fixture reminder");
        channel.sent(delivery.id(), 42L);
        assertThat(channel.reserveDelivery()).isNull();
        assertThat(channel.reminders()).extracting(OwnerChannel.Reminder::status).containsExactly("delivered", "cancelled");
    }

    @Test
    void freshGraphsDefaultToScheduleAndAnExistingGraphKeepsItsOwnGrants() {
        var path = data.resolve("legacy-personal.sqlite");
        var legacy = new KernelStore(path);
        var personal = legacy.openPersonal();
        var graph = legacy.snapshot(personal.id()).graph();
        assertThat(graph.agents().getFirst().path("permissions").valueStream().map(node -> node.asString()))
            .containsExactly("personal_schedule");
        var oldAgent = (ObjectNode) graph.agents().getFirst().deepCopy();
        oldAgent.remove("permissions");
        legacy.saveGraph(personal.id(), new KernelModels.SaveGraph("legacy", graph.revision(), graph.entryAgentId(),
            List.of(oldAgent), List.of()));
        legacy.database().write(connection -> {
            try (var sql = connection.createStatement()) {
                sql.execute("DROP TABLE builtin_preset_members");
                sql.execute("DROP TABLE builtin_preset_heads");
                sql.execute("DROP TABLE agent_template_copies");
                sql.execute("DROP TABLE agent_templates");
                sql.execute("DROP TABLE owner_calendar_drafts");
                sql.execute("PRAGMA user_version=2");
            }
            return null;
        });
        var migrated = new KernelStore(path);
        assertThat(migrated.openPersonal()).isEqualTo(personal);
        assertThat(migrated.snapshot(personal.id()).graph().agents().getFirst().has("permissions")).isFalse();
        assertThat(new CalendarDrafts(migrated, calendar).pending(null)).isEmpty();
    }

    private HttpResponse<String> ownerRequest(HttpClient client, String method, String path, boolean authenticated)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/personal/calendar" + path))
            .method(method, HttpRequest.BodyPublishers.noBody());
        if (authenticated) request.header("Authorization", "Bearer " + TOKEN);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static SessionTurns.Input input(String id) {
        return new SessionTurns.Input(id, "Controlled fixture request " + id);
    }

    private List<String> runTools(KernelModels.Project personal, String id, Call... calls) {
        return runToolsInSession(personal, personal.personalSessionId(), id, calls);
    }

    private List<String> runToolsInSession(KernelModels.Project personal, String sessionId, String id, Call... calls) {
        var contents = new AtomicReference<List<String>>();
        var turns = new SessionTurns(store, request -> {
            if (request.messages().stream().noneMatch(message -> "tool".equals(message.role())
                    && calls[calls.length - 1].callId().equals(message.callId()))) {
                return new Reply(request.requestId(), Message.assistant("", List.of(calls), "live-ref-" + id), Telemetry.unknown());
            }
            assertThat(request.messages().get(request.messages().size() - calls.length - 1).continuationRef())
                .isEqualTo("live-ref-" + id);
            contents.set(request.messages().subList(request.messages().size() - calls.length, request.messages().size())
                .stream().map(Message::content).toList());
            return new Reply(request.requestId(), Message.assistant("Fixture completed", List.of(), null), Telemetry.unknown());
        }, capabilities);
        assertThat(turns.execute(personal.id(), sessionId, input(id)).state()).isEqualTo("completed");
        return contents.get();
    }

    private static Call proposal(String callId, String name) {
        return new Call(callId, "calendar_propose_event", Map.of(
            "summary", name, "startsAt", START, "endsAt", END, "zone", ZONE));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CalendarFixture {
        @Bean CalendarTransport fakeCalendarTransport() { return new CalendarTransport(); }
        @Bean @Primary OwnerCalendar fixtureCalendar(CalendarTransport transport) {
            return new OwnerCalendar("fixture-calendar", transport);
        }
    }

    static class CalendarTransport implements OwnerCalendar.Transport {
        final Map<String, JsonNode> created = new ConcurrentHashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger posts = new AtomicInteger();
        final AtomicReference<Runnable> afterAvailability = new AtomicReference<>();

        @Override public OwnerCalendar.Response request(String method, String path, JsonNode body) {
            if (path.equals("/freeBusy")) {
                var ready = afterAvailability.getAndSet(null);
                if (ready != null) ready.run();
                return new OwnerCalendar.Response(200, JSON.readTree("""
                    {"calendars":{"fixture-calendar":{"busy":[]}}}
                    """));
            }
            if (method.equals("GET") && path.contains("events?")) {
                reads.incrementAndGet();
                return new OwnerCalendar.Response(200, JSON.valueToTree(Map.of("items", List.of(
                    Map.of("id", "fixture", "summary", PRIVATE_EVENT, "start", Map.of("dateTime", START),
                        "end", Map.of("dateTime", END))))));
            }
            if (method.equals("GET")) {
                var event = created.get(path.substring(path.lastIndexOf('/') + 1));
                return new OwnerCalendar.Response(event == null ? 404 : 200, event);
            }
            assertThat(path).isEqualTo("/calendars/fixture-calendar/events?sendUpdates=none");
            assertThat(body.has("attendees")).isFalse();
            posts.incrementAndGet();
            created.put(body.path("id").asString(), body);
            return new OwnerCalendar.Response(200, body);
        }
    }

    private void configure(KernelModels.Project project, String... permissions) {
        var graph = store.snapshot(project.id()).graph();
        var agent = (ObjectNode) graph.agents().getFirst().deepCopy();
        agent.putObject("route").put("model", "scripted").put("connectionId", "fixture");
        var configured = agent.putArray("permissions");
        for (String permission : permissions) {
            configured.add(permission);
        }
        store.saveGraph(project.id(), new KernelModels.SaveGraph("configure-" + graph.revision(), graph.revision(),
            graph.entryAgentId(), List.of(agent), List.of()));
    }

    private static Reply reply(Request request, Call call) {
        return new Reply(request.requestId(), Message.assistant("", List.of(call), null), Telemetry.unknown());
    }
}
