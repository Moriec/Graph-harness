package dev.graphharness.kernel;

import static dev.graphharness.kernel.ComparisonModels.*;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/comparisons")
final class ComparisonController {
    private final ComparisonStore comparisons;

    ComparisonController(ComparisonStore comparisons) {
        this.comparisons = comparisons;
    }

    @GetMapping
    List<Summary> list(@PathVariable String projectId) {
        return comparisons.list(projectId);
    }

    @PostMapping("/preview")
    Plan preview(@PathVariable String projectId, @RequestBody Input input) {
        return comparisons.preview(projectId, input);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Comparison start(@PathVariable String projectId, @RequestBody Input input) {
        return comparisons.start(projectId, input);
    }

    @GetMapping("/{comparisonId}")
    Report report(@PathVariable String projectId, @PathVariable String comparisonId) {
        return comparisons.report(projectId, comparisonId);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<KernelController.Problem> invalidJson() {
        return problem(KernelProblem.invalid("Request must contain valid JSON"));
    }
}
