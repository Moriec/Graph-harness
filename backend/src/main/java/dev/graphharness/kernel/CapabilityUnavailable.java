package dev.graphharness.kernel;

final class CapabilityUnavailable extends dev.graphharness.turn.TurnLoop.ToolFailure {
    CapabilityUnavailable(String code) {
        super(code);
    }
}
