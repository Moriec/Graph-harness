package dev.graphharness.llm;

import org.springframework.http.HttpStatus;

final class LlmProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    LlmProblem(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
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
