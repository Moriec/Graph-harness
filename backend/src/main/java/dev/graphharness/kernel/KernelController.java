package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelModels.*;

import java.util.List;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/kernel")
final class KernelController {
    private final KernelStore store;
    private final KernelEventStream streams;
    private final MemoryStore memory;

    private final Path projectsRoot;

    KernelController(KernelStore store, KernelEventStream streams, MemoryStore memory,
                     @Value("${HARNESS_PROJECTS_DIR:${user.home}/Graph Harness/Projects}") Path projectsRoot) {
        this.projectsRoot = projectsRoot;
        this.store = store;
        this.streams = streams;
        this.memory = memory;
    }

    @GetMapping("/projects")
    List<Project> projects() {
        return store.listProjects();
    }

    @DeleteMapping("/projects/{projectId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeProject(@PathVariable String projectId) {
        store.removeProject(projectId);
    }

    @PostMapping("/projects")
    Project openProject(@RequestBody OpenProject request) {
        return store.openProject(request.directory());
    }

    record CreateProject(String name, UUID commandId) {}

    @PostMapping("/projects/create")
    Project createProject(@RequestBody CreateProject input) {
        return ManagedProject.create(store, projectsRoot, input.name(), input.commandId());
    }

    @PostMapping("/personal")
    Project openPersonal() {
        return store.openPersonal();
    }

    private ProjectDocuments documents(String projectId) {
        return new ProjectDocuments(store.database().read(connection -> KernelStore.project(connection, projectId)));
    }

    @GetMapping("/projects/{projectId}/documents")
    ProjectDocuments.Catalog listDocuments(@PathVariable String projectId) {
        return documents(projectId).list();
    }

    @GetMapping("/projects/{projectId}/document")
    ProjectDocuments.Document readDocument(@PathVariable String projectId, @RequestParam(required = false) String skill) {
        return documents(projectId).read(skill);
    }

    @PutMapping("/projects/{projectId}/document")
    ProjectDocuments.Document saveDocument(@PathVariable String projectId, @RequestBody ProjectDocuments.Edit edit) {
        synchronized (ProjectDocuments.writeLock(projectId)) {
            return documents(projectId).save(edit);
        }
    }

    @GetMapping("/projects/{projectId}/snapshot")
    Snapshot snapshot(@PathVariable String projectId) {
        return store.snapshot(projectId);
    }

    @PutMapping("/projects/{projectId}/graph")
    Graph saveGraph(@PathVariable String projectId, @RequestBody SaveGraph request) {
        return store.saveGraph(projectId, request);
    }

    @PutMapping("/projects/{projectId}/layout/{agentId}")
    AgentPosition savePosition(@PathVariable String projectId, @PathVariable String agentId,
                               @RequestBody SavePosition request) {
        return store.savePosition(projectId, agentId, request);
    }

    @PostMapping("/projects/{projectId}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    Run startRun(@PathVariable String projectId, @RequestBody StartRun request) {
        return store.startRun(projectId, request);
    }

    @GetMapping("/projects/{projectId}/runs/{runId}")
    Run run(@PathVariable String projectId, @PathVariable String runId) {
        return store.getRun(projectId, runId);
    }

    @PostMapping("/projects/{projectId}/personal-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    Session openPersonalSession(@PathVariable String projectId, @RequestBody OpenPersonalSession request) {
        return store.openPersonalSession(projectId, request);
    }

    @PostMapping("/projects/{projectId}/sessions/{sessionId}/delete")
    PersonalConversations.Deleted deletePersonalSession(@PathVariable String projectId, @PathVariable String sessionId,
                                                        @RequestBody PersonalConversations.Delete request) {
        return memory.deleteConversation(projectId, sessionId, request);
    }

    @PostMapping("/projects/{projectId}/runs/{runId}/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    Session openRunSession(@PathVariable String projectId, @PathVariable String runId, @RequestBody OpenSession request) {
        return store.openRunSession(projectId, runId, request);
    }

    @GetMapping("/projects/{projectId}/sessions/{sessionId}/messages")
    List<Message> messages(@PathVariable String projectId, @PathVariable String sessionId) {
        return store.messages(projectId, sessionId);
    }

    @PostMapping("/projects/{projectId}/sessions/{sessionId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    Message appendMessage(@PathVariable String projectId, @PathVariable String sessionId,
                          @RequestBody AppendMessage request) {
        return store.appendMessage(projectId, sessionId, request);
    }

    @GetMapping("/projects/{projectId}/events")
    EventPage events(@PathVariable String projectId, @RequestParam(required = false) String after) {
        return store.events(projectId, after);
    }

    @GetMapping(path = "/projects/{projectId}/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> stream(@PathVariable String projectId, @RequestParam(required = false) String after,
                                      @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        String cursor = lastEventId == null || lastEventId.isEmpty() ? after : lastEventId;
        return ResponseEntity.ok().header("Cache-Control", "no-store")
            .body(streams.open(projectId, cursor));
    }

    @GetMapping("/presets")
    List<PresetModels.Preset> presets() {
        return store.listPresets();
    }

    @GetMapping("/presets/{id}")
    PresetModels.Preset preset(@PathVariable String id, @RequestParam(required = false) Long version) {
        return store.getPreset(id, version);
    }

    @PostMapping("/presets")
    PresetModels.Preset create(@RequestBody PresetModels.Create request) {
        return store.createPreset(request);
    }

    @PatchMapping("/presets/{id}")
    PresetModels.Preset rename(@PathVariable String id, @RequestBody PresetModels.Rename request) {
        return store.renamePreset(id, request.name());
    }

    @PostMapping("/presets/{id}/versions")
    PresetModels.Preset saveVersion(@PathVariable String id, @RequestBody PresetModels.SaveVersion request) {
        return store.savePresetConfiguration(id, request);
    }

    @PostMapping("/projects/{projectId}/preset-preview")
    PresetModels.Preview preview(@PathVariable String projectId, @RequestBody PresetModels.Selection request) {
        return store.previewPreset(projectId, request);
    }

    @PostMapping("/projects/{projectId}/preset")
    KernelModels.Graph apply(@PathVariable String projectId, @RequestBody PresetModels.Apply request) {
        return store.applyPreset(projectId, request);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<Problem> onProblem(KernelProblem failure) {
        return problem(failure);
    }

    static ResponseEntity<Problem> problem(KernelProblem failure) {
        if (failure.getCause() != null) {
            LoggerFactory.getLogger(KernelController.class).warn(failure.getMessage(), failure.getCause());
        }
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(new Problem(failure.code, failure.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> invalidJson() {
        return problem(KernelProblem.invalid("Request must contain valid JSON"));
    }

    private record OpenProject(String directory) {}
    record Problem(String code, String message) {}
}
