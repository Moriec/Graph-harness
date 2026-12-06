package dev.graphharness.kernel;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/mcp-servers")
final class ProjectMcpController {
    private final McpTools mcp;

    ProjectMcpController(McpTools mcp) {
        this.mcp = mcp;
    }

    @GetMapping
    List<ProjectMcpRegistry.Endpoint> servers(@PathVariable String projectId) {
        return mcp.servers(projectId);
    }

    @PostMapping
    List<McpTools.Descriptor> register(@PathVariable String projectId,
            @RequestBody ProjectMcpRegistry.Endpoint endpoint) {
        return mcp.register(projectId, endpoint);
    }

    @GetMapping("/{id}/tools")
    List<McpTools.Descriptor> discover(@PathVariable String projectId, @PathVariable String id) {
        return mcp.discover(projectId, id);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> onProblem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
