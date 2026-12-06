package dev.graphharness.kernel;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/preset-connections")
final class ProjectConnectionController {
    private final ProjectPresetReferenceAccess access;

    ProjectConnectionController(ProjectPresetReferenceAccess access) {
        this.access = access;
    }

    record Approval(boolean confirmed) {}

    @PutMapping("/{connectionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void grant(@PathVariable String projectId, @PathVariable String connectionId, @RequestBody Approval approval) {
        access.grant(projectId, connectionId, approval.confirmed());
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> onProblem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
