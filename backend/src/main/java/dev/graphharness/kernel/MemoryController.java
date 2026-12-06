package dev.graphharness.kernel;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/sessions/{sessionId}/memory")
final class MemoryController {
    private final MemoryStore memory;

    MemoryController(MemoryStore memory) {
        this.memory = memory;
    }

    @GetMapping
    List<MemoryStore.Hit> search(@PathVariable String projectId, @PathVariable String sessionId,
                                @RequestParam(required = false) String id,
                                @RequestParam(required = false) String taskId,
                                @RequestParam(required = false) String query,
                                @RequestParam(defaultValue = "10") int limit) {
        return memory.search(projectId, sessionId, id, taskId, query, limit);
    }

    @GetMapping("/saved")
    List<MemoryStore.Finding> saved(@PathVariable String projectId, @PathVariable String sessionId) {
        return memory.saved(projectId, sessionId);
    }

    @PostMapping("/proposals/{id}/skip")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void skip(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String id) {
        memory.skip(projectId, sessionId, id);
    }

    @GetMapping("/proposals")
    List<MemoryStore.Proposal> pending(@PathVariable String projectId, @PathVariable String sessionId) {
        return memory.pending(projectId, sessionId);
    }

    @GetMapping("/proposals/{id}")
    MemoryStore.Proposal review(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String id) {
        return memory.review(projectId, sessionId, id);
    }

    @PostMapping("/proposals")
    MemoryStore.Proposal propose(@PathVariable String projectId, @PathVariable String sessionId,
                                 @RequestBody MemoryStore.Propose input) {
        return memory.propose(projectId, sessionId, input);
    }

    record Confirmation(Boolean confirmed) {}

    @PostMapping("/forget-proposals")
    MemoryStore.ForgetDraft proposeForget(@PathVariable String projectId, @PathVariable String sessionId,
                                          @RequestBody MemoryStore.ProposeForget input) {
        return memory.proposeForget(projectId, sessionId, input);
    }

    @PostMapping("/proposals/{id}/forget")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void forget(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String id,
                @RequestBody Confirmation input) {
        memory.forget(projectId, sessionId, id, Boolean.TRUE.equals(input.confirmed()));
    }

    @PostMapping("/proposals/{id}/confirm")
    MemoryStore.Finding confirm(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String id,
                                @RequestBody Confirmation input) {
        return memory.confirm(projectId, sessionId, id, Boolean.TRUE.equals(input.confirmed()));
    }

    @GetMapping("/{id}/source")
    MemoryStore.Source source(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String id) {
        return memory.source(projectId, sessionId, id);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return ResponseEntity.status(failure.status).body(new KernelController.Problem(failure.code, failure.getMessage()));
    }
}
