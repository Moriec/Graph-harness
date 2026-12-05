package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.*;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Bounds the serialized input envelope. The session journal remains the source of full messages.
 */
final class ContextWindow {
    private static final JsonMapper JSON = new JsonMapper();
    private final int limit;

    record Fitted(Request request, int omitted, int bytes) {}

    ContextWindow(int limit) {
        if (limit < 1024 || limit > 8_388_608)
            throw new IllegalArgumentException("Invalid context byte limit");
        this.limit = limit;
    }

    Fitted fit(Request original) {
        var all = protocolHistory(original.messages());
        int discarded = original.messages().size() - all.size();
        var empty = with(original, List.of());
        int envelope = size(empty);
        // Sum message sizes before serializing a potentially very large history.
        long total = envelope;
        int systemCount = 0;
        var widths = new int[all.size()];
        for (int i = 0; i < all.size(); i++) {
            widths[i] = JSON.writeValueAsBytes(all.get(i)).length;
            total += widths[i] + (i == 0 ? 0 : 1);
            if (i == systemCount && all.get(i).role().equals("system")) systemCount++;
        }
        if (total <= limit)
            return new Fitted(
                    discarded == 0 ? original : with(original, all), discarded, (int) total);
        int current = all.size() - 1;
        while (current >= systemCount && !"user".equals(all.get(current).role())) current--;
        if (current < systemCount) throw tooLarge();
        var required = new ArrayList<>(all.subList(0, systemCount));
        var active = new ArrayList<>(all.subList(current, all.size()));
        required.addAll(active);
        if (size(with(original, required)) > limit) {
            var toolIndexes = new ArrayList<Integer>();
            for (int i = 0; i < active.size(); i++) {
                var m = active.get(i);
                if (!"tool".equals(m.role())) continue;
                toolIndexes.add(i);
                required.set(systemCount + i, excerpt(m, 0));
            }
            int space = limit - size(with(original, required));
            if (space < 0) throw tooLarge();
            for (int j = 0; j < toolIndexes.size(); j++) {
                int i = toolIndexes.get(j);
                var m = active.get(i);
                int budget = space / (toolIndexes.size() - j);
                int base = JSON.writeValueAsBytes(required.get(systemCount + i)).length;
                int full = JSON.writeValueAsBytes(m).length;
                Message chosen = m;
                if (full > base + budget) {
                    int lo = 0, hi = Math.min(m.content().length(), budget);
                    while (lo < hi) {
                        int mid = (lo + hi + 1) / 2;
                        if (JSON.writeValueAsBytes(excerpt(m, mid)).length <= base + budget)
                            lo = mid;
                        else hi = mid - 1;
                    }
                    chosen = excerpt(m, lo);
                }
                active.set(i, chosen);
                space -= JSON.writeValueAsBytes(chosen).length - base;
                required.set(systemCount + i, chosen);
            }
        }
        int available = limit - size(with(original, required));
        if (available < 0) throw tooLarge();
        int remaining = available - Math.min(1200, available / 2);
        int cut = current;
        // Only retain whole older user turns. An assistant call and all its results move together.
        while (cut > systemCount) {
            int start = cut - 1;
            while (start > systemCount && !"user".equals(all.get(start).role())) start--;
            long cost = 0;
            for (int i = start; i < cut; i++) cost += widths[i] + 1L;
            if (cost > remaining) break;
            cut = start;
            remaining -= (int) cost;
        }
        var result = new ArrayList<>(all.subList(0, systemCount));
        result.addAll(all.subList(cut, current));
        result.addAll(active);
        if (cut > systemCount) {
            String note =
                    extract(
                            all.subList(systemCount, cut),
                            limit - size(with(original, result)) - 100);
            if (!note.isEmpty()) result.add(systemCount, Message.user(note));
        }
        var request = with(original, result);
        if (size(request) > limit) throw tooLarge();
        return new Fitted(request, discarded + cut - systemCount, size(request));
    }

    private static Message excerpt(Message m, int length) {
        String preview = length == 0 ? "" : clip(m.content(), length);
        return new Message(
                m.role(),
                m.text(),
                m.toolCalls(),
                m.continuationRef(),
                m.callId(),
                m.status(),
                preview + " [full result in session history, call " + m.callId() + "]");
    }

    /**
     * Old or interrupted records can contain standalone tool replies. Forward only complete
     * batches.
     */
    private static List<Message> protocolHistory(List<Message> messages) {
        var clean = new ArrayList<Message>();
        for (int i = 0; i < messages.size(); ) {
            var message = messages.get(i++);
            if ("tool".equals(message.role())) continue;
            if (!"assistant".equals(message.role())
                    || message.toolCalls() == null
                    || message.toolCalls().isEmpty()) {
                clean.add(message);
                continue;
            }
            var expected = new HashSet<String>();
            message.toolCalls().forEach(call -> expected.add(call.callId()));
            int start = i;
            boolean valid = expected.size() == message.toolCalls().size();
            while (i < messages.size() && "tool".equals(messages.get(i).role())) {
                if (!expected.remove(messages.get(i++).callId())) valid = false;
            }
            if (valid && expected.isEmpty()) {
                clean.add(message);
                clean.addAll(messages.subList(start, i));
            }
        }
        return clean;
    }

    private static int size(Request request) {
        return JSON.writeValueAsBytes(request).length;
    }

    private static Request with(Request r, List<Message> messages) {
        return new Request(
                r.requestId(),
                r.scope(),
                r.route(),
                List.copyOf(messages),
                r.tools(),
                r.maxOutputTokens(),
                r.deadline());
    }

    private static GatewayFailure tooLarge() {
        return new GatewayFailure("context_too_large", "not_sent", Telemetry.unknown());
    }

    private static String clip(String s, int chars) {
        if (s.length() <= chars) return s;
        int end = Character.isHighSurrogate(s.charAt(chars - 1)) ? chars - 1 : chars;
        return s.substring(0, end) + "…";
    }

    private static String extract(List<Message> omitted, int budget) {
        String header = "Earlier session excerpts (full messages in history):";
        int used = header.length();
        var notes = new LinkedHashSet<String>();
        for (int pass = 0; pass < 2 && used < budget; pass++) {
            for (var m : omitted.reversed()) {
                String text = m.content() != null ? m.content() : m.text();
                if (text == null) continue;
                for (String line : text.split("\\R", 128)) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    boolean salient =
                            lower.contains("?")
                                    || List.of(
                                                    "реш",
                                                    "источник",
                                                    "критери",
                                                    "договор",
                                                    "открыт",
                                                    "http",
                                                    "artifact",
                                                    "source",
                                                    "decid",
                                                    "decision",
                                                    "must",
                                                    "criterion",
                                                    "agreed")
                                            .stream()
                                            .anyMatch(lower::contains);
                    if (line.isBlank() || (pass == 0) != salient) continue;
                    String entry =
                            m.role()
                                    + (m.callId() == null ? "" : "[" + m.callId() + "]")
                                    + ": "
                                    + clip(line.strip(), 320);
                    int cost = JSON.writeValueAsBytes(entry).length + 2;
                    if (used + cost <= budget && notes.add(entry)) used += cost;
                }
            }
        }
        return budget < header.length() ? "" : header + "\n" + String.join("\n", notes.reversed());
    }
}
