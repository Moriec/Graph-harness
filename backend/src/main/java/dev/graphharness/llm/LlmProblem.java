package dev.graphharness.llm;

import dev.graphharness.kernel.GatewayAccounting.Measurement;
import org.springframework.http.HttpStatus;

final class LlmProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Measurement accounting;

    LlmProblem(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    private LlmProblem(HttpStatus status, String code, String message, Measurement accounting) {
        super(message);
        this.status = status;
        this.code = code;
        this.accounting = accounting;
    }

    Measurement accounting() { return accounting; }

    LlmProblem withAccounting(Measurement measurement) {
        return new LlmProblem(status, code, getMessage(), measurement);
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    static LlmProblem invalid(String message) {
        return new LlmProblem(HttpStatus.BAD_REQUEST, "invalid_input", message);
    }
}
