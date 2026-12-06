package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.Message;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class HarnessInstructions {
    static final Message MESSAGE = load();

    private HarnessInstructions() {}

    private static Message load() {
        String path = "/kernel/agent-instructions.md";
        try (var stream = HarnessInstructions.class.getResourceAsStream(path)) {
            if (stream == null) throw new IllegalStateException("Missing " + path);
            String text = new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
            return new Message("system", text, null, null, null, null, null);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }
}
