package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelRouting.Ask;
import dev.graphharness.kernel.KernelRouting.Conversation;
import dev.graphharness.kernel.KernelRouting.ConversationMessage;
import dev.graphharness.kernel.KernelRouting.Handoff;
import dev.graphharness.kernel.KernelRouting.Peers;
import dev.graphharness.kernel.KernelRouting.Question;
import dev.graphharness.kernel.KernelRouting.Reply;
import dev.graphharness.kernel.KernelRouting.RoutedMessage;
import dev.graphharness.kernel.KernelRouting.Transfer;
import dev.graphharness.kernel.KernelRouting.TransferInput;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}")
final class KernelRoutingController {
    private final KernelRouting routing;

    KernelRoutingController(KernelRouting routing) {
        this.routing = routing;
    }

    @GetMapping("/agents/{agentId}/peers")
    Peers peers(@PathVariable String projectId, @PathVariable String agentId) {
        return routing.peers(projectId, agentId);
    }

    @GetMapping("/runs/{runId}/conversation")
    Conversation conversation(@PathVariable String projectId, @PathVariable String runId) {
        return routing.conversation(projectId, runId);
    }

    @PostMapping("/runs/{runId}/conversation/handoff")
    Conversation handoff(@PathVariable String projectId, @PathVariable String runId, @RequestBody Handoff input) {
        return routing.handoff(projectId, runId, input);
    }

    @PostMapping("/runs/{runId}/conversation/messages")
    @ResponseStatus(HttpStatus.CREATED)
    RoutedMessage message(@PathVariable String projectId, @PathVariable String runId,
                          @RequestBody ConversationMessage input) {
        return routing.message(projectId, runId, input);
    }

    @PostMapping("/sessions/{sessionId}/questions")
    @ResponseStatus(HttpStatus.CREATED)
    Question ask(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody Ask input) {
        return routing.ask(projectId, sessionId, input);
    }

    @GetMapping("/questions/{questionId}")
    Question question(@PathVariable String projectId, @PathVariable String questionId) {
        return routing.question(projectId, questionId);
    }

    @PostMapping("/questions/{questionId}/reply")
    Question reply(@PathVariable String projectId, @PathVariable String questionId, @RequestBody Reply input) {
        return routing.reply(projectId, questionId, input);
    }

    @PostMapping("/sessions/{sessionId}/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    Transfer transfer(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody TransferInput input) {
        return routing.transfer(projectId, sessionId, input);
    }

    @GetMapping("/sessions/{sessionId}/transfers/{taskId}")
    Transfer transferStatus(@PathVariable String projectId, @PathVariable String sessionId, @PathVariable String taskId) {
        return routing.transferStatus(projectId, sessionId, taskId);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
