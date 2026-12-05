package dev.graphharness.llm;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/v1/llm")
final class LlmController {
    private final LlmSettings settings;
    private final LlmGateway gateway;

    LlmController(LlmSettings settings, LlmGateway gateway) {
        this.settings = settings;
        this.gateway = gateway;
    }

    record ApiKeyInput(String label, String apiKey) {
        @Override
        public String toString() {
            return "API key connection input";
        }
    }

    record ProviderKeyInput(LlmSettings.Provider provider, String label, String apiKey) {
        @Override
        public String toString() {
            return "API key connection input";
        }
    }

    record RoleInput(String name, String connectionId, String model) { }
    record Prompt(String prompt) { }
    record Problem(String code, String message) { }

    @GetMapping("/settings")
    LlmSettings.Snapshot settings() {
        return settings.snapshot();
    }

    @PostMapping("/connections/openai")
    @ResponseStatus(HttpStatus.CREATED)
    LlmSettings.Connection addOpenAi(@RequestBody ApiKeyInput input) {
        return settings.addApiKey(input.label(), input.apiKey(), LlmSettings.Provider.OPENAI);
    }

    @PostMapping("/connections/api-key")
    @ResponseStatus(HttpStatus.CREATED)
    LlmSettings.Connection addProvider(@RequestBody ProviderKeyInput input) {
        return settings.addApiKey(input.label(), input.apiKey(), input.provider());
    }

    @DeleteMapping("/connections/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeConnection(@PathVariable String id) {
        settings.removeConnection(id);
    }

    @PostMapping("/chatgpt/sign-in")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void startSignIn() {
        settings.startSignIn();
    }

    @DeleteMapping("/chatgpt/sign-in")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancelSignIn() {
        settings.cancelSignIn();
    }

    @DeleteMapping("/chatgpt/registration")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void forgetChatGpt() {
        settings.forgetChatGpt();
    }

    @GetMapping("/connections/{id}/models")
    List<LlmSettings.Model> models(@PathVariable String id) {
        return settings.models(id);
    }

    @PutMapping("/roles/{id}")
    LlmSettings.Role saveRole(@PathVariable UUID id, @RequestBody RoleInput input) {
        return settings.saveRole(id, input.name(), input.connectionId(), input.model());
    }

    @DeleteMapping("/roles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteRole(@PathVariable UUID id) {
        settings.deleteRole(id);
    }

    @PostMapping("/roles/{id}/respond")
    LlmGateway.Reply respond(@PathVariable UUID id, @RequestBody Prompt input) {
        return gateway.respond(id, input.prompt());
    }

    @PostMapping("/roles/{id}/test")
    LlmGateway.Reply toolCheck(@PathVariable UUID id) {
        return gateway.testTool(id);
    }

    @ExceptionHandler(LlmProblem.class)
    ResponseEntity<Problem> handleProblem(LlmProblem problem) {
        return ResponseEntity.status(problem.status()).body(new Problem(problem.code(), problem.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Problem invalidRequest() {
        return new Problem("invalid_input", "Некорректные данные запроса.");
    }
}
