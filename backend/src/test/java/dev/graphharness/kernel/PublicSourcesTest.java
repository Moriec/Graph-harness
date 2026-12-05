package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;

import dev.graphharness.turn.TurnLoop.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

class PublicSourcesTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();
    final List<URI> requests = new ArrayList<>();
    final String repo = "Moriec/Graph-harness";

    PublicSources.Response fixture(URI url) {
        requests.add(url);
        return switch (url.getHost()) {
            case "api.github.com" ->
                    new PublicSources.Response(
                            200, "{\"title\":\"Contract\",\"state\":\"open\",\"merged\":false}");
            case "www.bing.com" ->
                    new PublicSources.Response(
                            200,
                            "<rss><channel><item><title>SQLite"
                                + " WAL</title><link>https://sqlite.org/wal.html</link></item></channel></rss>");
            case "store.steampowered.com" ->
                    new PublicSources.Response(
                            200,
                            "{\"items\":[{\"name\":\"Stardew"
                                + " Valley\",\"id\":413150,\"price\":{\"currency\":\"USD\",\"final\":1499}}]}");
            case "catalog.gog.com" ->
                    new PublicSources.Response(
                            200,
                            "{\"products\":[{\"title\":\"Stardew"
                                + " Valley\",\"storeLink\":\"https://www.gog.com/en/game/stardew_valley\",\"price\":{\"finalMoney\":{\"amount\":\"14.99\",\"currency\":\"USD\"}}}]}");
            default -> throw new AssertionError(url);
        };
    }

    String session(
            String name, String arg, String value, PublicSources.Fetch fetch, boolean grant) {
        var kernel = new KernelStore(temp.resolve("sessions.sqlite"));
        var project = kernel.openPersonal();
        var graph = kernel.snapshot(project.id()).graph();
        String id = graph.entryAgentId();
        var agent = json.createObjectNode().put("id", id).put("name", "Research");
        agent.putObject("route").put("model", "demo").put("connectionId", "controlled");
        if (grant) agent.putArray("permissions").add(name);
        kernel.saveGraph(
                project.id(),
                new KernelModels.SaveGraph(
                        UUID.randomUUID().toString(),
                        graph.revision(),
                        id,
                        List.of(agent),
                        List.of()));
        var tool = new PublicSources(fetch, Map.of(project.id(), repo), Clock.systemUTC());
        String callId = UUID.randomUUID().toString();
        var turns =
                new SessionTurns(
                        kernel,
                        req -> {
                            var last = req.messages().getLast();
                            var message =
                                    "tool".equals(last.role())
                                            ? Message.assistant(last.content(), List.of(), null)
                                            : Message.assistant(
                                                    "",
                                                    List.of(
                                                            new Call(
                                                                    callId,
                                                                    name,
                                                                    Map.of(arg, value))),
                                                    null);
                            return new Reply(req.requestId(), message, Telemetry.unknown());
                        },
                        List.of(tool));
        var result =
                turns.execute(
                        project.id(),
                        project.personalSessionId(),
                        new SessionTurns.Input(callId, value));
        assertEquals(grant ? "completed" : "permission_denied", result.state());
        return result.text();
    }

    @Test
    void exchangesScopedResultsWithModel() {
        assertTrue(
                session("web_search", "query", "SQLite WAL", this::fixture, true)
                        .contains("https://sqlite.org/wal.html"));
        String link = "https://github.com/" + repo + "/pull/8";
        var pr = json.readTree(session("github_read", "url", link, this::fixture, true));
        assertEquals(link, pr.path("url").asString());
        assertEquals("Contract", pr.path("title").asString());
        assertEquals("open", pr.path("status").asString());
        assertEquals(repo, pr.path("repository").asString());
        var offers =
                json.readTree(
                                session(
                                        "market_compare",
                                        "query",
                                        "Stardew Valley",
                                        this::fixture,
                                        true))
                        .path("offers");
        assertEquals(2, offers.size());
        for (var offer : offers) {
            assertEquals("USD", offer.path("currency").asString());
            assertEquals("14.99", offer.path("price").asString());
            assertDoesNotThrow(() -> Instant.parse(offer.path("retrievedAt").asString()));
        }
        assertEquals(4, requests.size());
        session("web_search", "query", "SQLite WAL", this::fixture, false);
        assertEquals(4, requests.size());
        assertTrue(
                session(
                                "github_read",
                                "url",
                                "https://github.com/other/project/issues/2",
                                this::fixture,
                                true)
                        .contains("access_denied"));
        assertEquals(4, requests.size());
    }

    @Test
    void distinguishesEmptyFailureAndPartial() {
        assertTrue(
                session(
                                "web_search",
                                "query",
                                "test",
                                u -> new PublicSources.Response(200, "<rss><channel/></rss>"),
                                true)
                        .contains("empty"));
        assertTrue(
                session(
                                "web_search",
                                "query",
                                "test",
                                u -> new PublicSources.Response(429, ""),
                                true)
                        .contains("unavailable"));
        assertTrue(
                session(
                                "github_read",
                                "url",
                                "https://github.com/" + repo + "/issues/2",
                                u -> new PublicSources.Response(404, ""),
                                true)
                        .contains("access_denied"));
        var partial =
                json.readTree(
                        session(
                                "market_compare",
                                "query",
                                "Stardew Valley",
                                u ->
                                        u.getHost().equals("catalog.gog.com")
                                                ? new PublicSources.Response(503, "")
                                                : fixture(u),
                                true));
        assertEquals(1, partial.path("offers").size());
        assertTrue(partial.path("sources").toString().contains("unavailable"));
        var edition =
                json.readTree(session("market_compare", "query", "Stardew", this::fixture, true));
        assertEquals(0, edition.path("offers").size());
        assertTrue(edition.path("sources").toString().contains("not_comparable"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "HARNESS_PUBLIC_LIVE", matches = "1")
    void liveServicesThroughSession() {
        var fetch = PublicSources.http(null);
        var pr =
                json.readTree(
                        session(
                                "github_read",
                                "url",
                                "https://github.com/" + repo + "/pull/8",
                                fetch,
                                true));
        assertFalse(pr.path("title").asString("").isBlank(), pr.toString());
        var web =
                json.readTree(
                        session(
                                "web_search",
                                "query",
                                "SQLite write ahead logging sqlite.org",
                                fetch,
                                true));
        assertFalse(web.path("results").isEmpty(), web.toString());
        var market =
                json.readTree(session("market_compare", "query", "Stardew Valley", fetch, true));
        assertEquals(2, market.path("offers").size(), market.toString());
        System.out.println("LIVE_PUBLIC_SOURCES " + pr + " " + web + " " + market);
    }
}
