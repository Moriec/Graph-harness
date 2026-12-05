package dev.graphharness.kernel;

import org.springframework.http.HttpStatus;

final class KernelProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    KernelProblem(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    KernelProblem(HttpStatus status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    static KernelProblem invalid(String message) {
        return new KernelProblem(HttpStatus.BAD_REQUEST, "invalid_request", message);
    }

    static KernelProblem conflict(String code, String message) {
        return new KernelProblem(HttpStatus.CONFLICT, code, message);
    }

    static KernelProblem missing(String resource) {
        return new KernelProblem(HttpStatus.NOT_FOUND, "not_found", resource + " not found");
    }

    static KernelProblem unavailable(String message, Throwable cause) {
        return new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable", message, cause);
    }
}
