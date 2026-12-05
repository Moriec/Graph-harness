package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

@Component
final class PublicSources implements AgentCapability {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int LIMIT = 2_000_000;

    record Response(int code, String body) {}

    interface Fetch {
        Response get(URI uri) throws Exception;
    }

    private final Fetch fetch;
    private final Map<String, String> repos;
    private final Clock clock;

    private static Tool tool(String name, String description, String key) {
        return new Tool(
                name,
                description,
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(key, Map.of("type", "string", "minLength", 1, "maxLength", 300)),
                        "required",
                        List.of(key),
                        "additionalProperties",
                        false));
    }

    private static final List<Tool> TOOLS =
            List.of(
                    tool("web_search", "Find source titles and URLs on the web", "query"),
                    tool(
                            "github_read",
                            "Read a GitHub issue or pull request in the configured repository",
                            "url"),
                    tool(
                            "market_compare",
                            "Compare exact-title US digital PC game offers on Steam and GOG",
                            "query"));

    @org.springframework.beans.factory.annotation.Autowired
    PublicSources(
            @Value("${HARNESS_GITHUB_REPOS_FILE:}") String file,
            @Value("${HARNESS_GITHUB_READ_TOKEN:}") String token)
            throws IOException {
        this(
                http(token),
                file.isBlank()
                        ? Map.of()
                        : JSON.readValue(
                                Files.readString(Path.of(file)),
                                new TypeReference<Map<String, String>>() {}),
                Clock.systemUTC());
    }

    PublicSources(Fetch fetch, Map<String, String> repos, Clock clock) {
        this.fetch = fetch;
        this.repos = Map.copyOf(repos);
        this.clock = clock;
        if (repos.values().stream().anyMatch(v -> (!v.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") || Arrays.stream(v.split("/")).anyMatch(part -> part.equals(".") || part.equals("..")))))
            throw new IllegalArgumentException("Invalid repository");
    }

    static Fetch http(String token) {
        var client =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        return uri -> {
            var request =
                    HttpRequest.newBuilder(uri)
                            .timeout(Duration.ofSeconds(18))
                            .header("User-Agent", "Graph-Harness/1.0");
            if ("api.github.com".equals(uri.getHost()) && token != null && !token.isBlank())
                request.header("Authorization", "Bearer " + token);
            var rsp =
                    client.send(
                            request.GET().build(),
                            info ->
                                    HttpResponse.BodySubscribers.limiting(
                                            HttpResponse.BodySubscribers.ofString(
                                                    StandardCharsets.UTF_8),
                                            LIMIT));
            return new Response(rsp.statusCode(), rsp.body());
        };
    }

    public List<Tool> tools(Context context) {
        if (!context.agent().path("permissions").isArray()) return List.of();
        var grants =
                context.agent().path("permissions").valueStream().map(n -> n.asString("")).toList();
        return TOOLS.stream().filter(t -> grants.contains(t.name())).toList();
    }

    public String execute(Context context, Call call) {
        if (tools(context).stream().noneMatch(t -> t.name().equals(call.name())))
            throw new SecurityException();
        var key = call.name().equals("github_read") ? "url" : "query";
        if (call.arguments().size() != 1
                || !(call.arguments().get(key) instanceof String value)
                || value.isBlank()
                || value.length() > 300) throw new IllegalArgumentException("Invalid query");
        try {
            return JSON.writeValueAsString(
                    switch (call.name()) {
                        case "web_search" -> search(value.strip());
                        case "github_read" ->
                                github(repos.get(context.project().id()), value.strip());
                        case "market_compare" -> market(value.strip());
                        default -> throw new SecurityException();
                    });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{\"status\":\"unavailable\"}";
        } catch (Exception e) {
            return "{\"status\":\"unavailable\"}";
        }
    }

    static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private Object github(String repo, String link) throws Exception {
        if (repo == null) return Map.of("status", "access_denied");
        URI u;
        try {
            u = URI.create(link);
        } catch (IllegalArgumentException ex) {
            return Map.of("status", "invalid_url");
        }
        var m =
                java.util.regex.Pattern.compile(
                                "/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/(pull|issues)/([1-9][0-9]{0,15})/?")
                        .matcher(u.getRawPath() == null ? "" : u.getRawPath());
        if (!"https".equals(u.getScheme())
                || !"github.com".equalsIgnoreCase(u.getRawAuthority())
                || !m.matches()
                || !repo.equalsIgnoreCase(m.group(1))) return Map.of("status", "access_denied");
        boolean pr = m.group(2).equals("pull");
        String number = m.group(3);
        var rsp =
                fetch.get(
                        URI.create(
                                "https://api.github.com/repos/"
                                        + repo
                                        + "/"
                                        + (pr ? "pulls" : "issues")
                                        + "/"
                                        + number));
        if (List.of(401, 403, 404).contains(rsp.code())) return Map.of("status", "access_denied");
        var data = object(rsp);
        String title = data.path("title").asString(""), state = data.path("state").asString("");
        if (title.isBlank() || !List.of("open", "closed").contains(state)) throw new IOException();
        return Map.of(
                "repository",
                repo,
                "title",
                title,
                "status",
                pr && data.path("merged").asBoolean(false) ? "merged" : state,
                "url",
                "https://github.com/" + repo + "/" + m.group(2) + "/" + number);
    }

    private static JsonNode object(Response r) throws IOException {
        if (r.code() != 200) throw new IOException();
        var body = JSON.readTree(r.body());
        if (!body.isObject()) throw new IOException();
        return body;
    }

    private static String child(Element e, String tag) {
        var item = e.getElementsByTagName(tag).item(0);
        return item == null ? "" : item.getTextContent().strip();
    }

    private Object search(String q) throws Exception {
        var rsp = fetch.get(URI.create("https://www.bing.com/search?format=rss&q=" + encode(q)));
        if (rsp.code() != 200) throw new IOException();
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(rsp.body())));
        if (!doc.getDocumentElement().getTagName().equals("rss")) throw new IOException();
        var items = doc.getElementsByTagName("item");
        var results = new ArrayList<Map<String, String>>();
        for (int i = 0; i < items.getLength() && results.size() < 6; i++) {
            Element item = (Element) items.item(i);
            String title = child(item, "title"), link = child(item, "link");
            if (!title.isBlank() && webUrl(link)) results.add(Map.of("title", title, "url", link));
        }
        return Map.of("status", results.isEmpty() ? "empty" : "ok", "results", results);
    }

    private static boolean webUrl(String value) {
        try {
            var u = URI.create(value);
            return u.getHost() != null
                    && u.getUserInfo() == null
                    && ("http".equals(u.getScheme()) || "https".equals(u.getScheme()));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private Object market(String q) {
        var offers = new ArrayList<Object>();
        var statuses = new LinkedHashMap<String, String>();
        for (String source : List.of("Steam", "GOG")) {
            try {
                var offer = offer(source, q);
                if (offer != null) offers.add(offer);
                statuses.put(source, offer == null ? "not_comparable" : "ok");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                statuses.put(source, "unavailable");
            } catch (Exception ex) {
                System.getLogger(PublicSources.class.getName()).log(System.Logger.Level.INFO, "Reading {0} failed ({1})", source, ex.getClass().getSimpleName());
                statuses.put(source, "unavailable");
            }
        }
        return Map.of(
                "query",
                q,
                "region",
                "US",
                "format",
                "US digital PC listing (matched by exact title)",
                "offers",
                offers,
                "sources",
                statuses);
    }

    private Object offer(String source, String q) throws Exception {
        boolean steam = source.equals("Steam");
        var uri =
                URI.create(
                        steam
                                ? "https://store.steampowered.com/api/storesearch/?term="
                                        + encode(q)
                                        + "&l=english&cc=US"
                                : "https://catalog.gog.com/v1/catalog?limit=6&query="
                                        + encode(q)
                                        + "&countryCode=US&currencyCode=USD&locale=en-US");
        var items = object(fetch.get(uri)).path(steam ? "items" : "products");
        if (!items.isArray()) throw new IOException();
        for (var item : items) {
            String title = item.path(steam ? "name" : "title").asString("");
            if (steam && item.has("type") && !"app".equals(item.path("type").asString(""))) continue;
            if (!steam && item.has("productType") && !"game".equalsIgnoreCase(item.path("productType").asString(""))) continue;
            if (!q.equalsIgnoreCase(title.strip())) continue;
            var price = item.path("price");
            if (!steam) price = price.path("finalMoney");
            if (!"USD".equals(price.path("currency").asString(""))) continue;
            String link;
            BigDecimal amount;
            if (steam) {
                if (!price.path("final").isIntegralNumber()
                        || !item.path("id").isIntegralNumber()
                        || item.path("id").asLong() <= 0) continue;
                amount = BigDecimal.valueOf(price.path("final").asLong(), 2);
                link = "https://store.steampowered.com/app/" + item.path("id").asLong() + "/";
            } else {
                link = item.path("storeLink").asString("");
                if (!webUrl(link)
                        || !"www.gog.com".equalsIgnoreCase(URI.create(link).getRawAuthority())
                        || !"https".equals(URI.create(link).getScheme())) continue;
                amount = new BigDecimal(price.path("amount").asString(""));
            }
            if (amount.signum() < 0) continue;
            return Map.of(
                    "source",
                    source,
                    "title",
                    title,
                    "price",
                    amount.toPlainString(),
                    "currency",
                    "USD",
                    "url",
                    link,
                    "retrievedAt",
                    clock.instant().toString());
        }
        return null;
    }
}
