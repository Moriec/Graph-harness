package dev.graphharness.kernel;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel")
final class AgentTemplateController {
    private final KernelStore store;

    AgentTemplateController(KernelStore store) {
        this.store = store;
    }

    @GetMapping("/agent-templates")
    List<AgentTemplateLibrary.Template> templates() {
        return store.agentTemplates();
    }

    @PostMapping("/agent-templates")
    @ResponseStatus(HttpStatus.CREATED)
    AgentTemplateLibrary.Template create(@RequestBody PresetModels.Agent input) {
        return store.createAgentTemplate(input);
    }

    @PutMapping("/agent-templates/{id}")
    AgentTemplateLibrary.Template update(@PathVariable String id, @RequestBody AgentTemplateLibrary.Edit input) {
        return store.editAgentTemplate(id, input);
    }

    @DeleteMapping("/agent-templates/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String id, @RequestParam Long version) {
        store.removeAgentTemplate(id, version);
    }

    @PostMapping("/projects/{projectId}/agent-template-preview")
    AgentTemplateLibrary.Preview preview(@PathVariable String projectId, @RequestBody AgentTemplateLibrary.Selection input) {
        return store.previewAgentTemplate(projectId, input);
    }

    @PostMapping("/projects/{projectId}/agent-template")
    KernelModels.Graph add(@PathVariable String projectId, @RequestBody AgentTemplateLibrary.Add input) {
        return store.addAgentTemplate(projectId, input);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> onProblem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
