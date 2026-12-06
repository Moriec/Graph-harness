package dev.graphharness.kernel;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/miniapp")
final class TelegramMiniAppController {
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int MAX_REQUEST_BYTES = 32_768;
    private static final Pattern COMMAND_UUID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private final KernelStore store;
    private final TelegramMiniAppAuth auth;
    private final SessionTurns turns;

    TelegramMiniAppController(KernelStore store, TelegramMiniAppAuth auth, SessionTurns turns) {
        this.store = store;
        this.auth = auth;
        this.turns = turns;
    }

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    ClassPathResource index() {
        return new ClassPathResource("static/miniapp/index.html");
    }

    private record Request(String initData, String projectId, String taskId, String commandId, String text) {
        @Override public String toString() { return "Mini App request"; }
    }

    @PostMapping(value = "/overview", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    TelegramMiniAppWork.Overview overview(HttpServletRequest request) throws IOException {
        var input = read(request);
        return store.database().read(db -> {
            auth.requireOwner(db, input.initData());
            return TelegramMiniAppWork.overview(db);
        });
    }

    @PostMapping(value = "/conversation", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    TelegramMiniAppWork.Conversation conversation(HttpServletRequest request) throws IOException {
        var input = read(request);
        return store.database().read(db -> {
            auth.requireOwner(db, input.initData());
            return TelegramMiniAppWork.conversation(db, input.projectId(), input.taskId());
        });
    }

    record MessageResult(String state) {}

    @PostMapping(value = "/message", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    MessageResult message(HttpServletRequest request) throws IOException {
        var input = read(request);
        KernelDatabase.Operation<String> resolveSession = db -> {
            auth.requireOwner(db, input.initData());
            return TelegramMiniAppWork.writableSession(db, input.projectId(), input.taskId());
        };
        String session = store.database().read(resolveSession);
        if (input.text() == null || input.text().isBlank() || input.text().length() > 4000) {
            throw KernelProblem.invalid("Введите сообщение длиной до 4000 символов.");
        }
        String id = input.commandId();
        if (id == null || !COMMAND_UUID.matcher(id).matches()) {
            throw KernelProblem.invalid("Некорректный идентификатор сообщения.");
        }
        var command = new SessionTurns.Input("telegram:miniapp:" + id.toLowerCase(Locale.ROOT), input.text());
        var outcome = turns.executeAuthorized(input.projectId(), session, command, resolveSession);
        return new MessageResult(TurnObservationStore.safeState(outcome.state()));
    }

    private Request read(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (bytes.length > MAX_REQUEST_BYTES) throw KernelProblem.invalid("Слишком большой запрос.");
        try {
            var input = JSON.readValue(bytes, Request.class);
            if (input != null) return input;
        } catch (JacksonException invalid) {
            // Parser messages can contain signed launch data. Return only a fixed error.
        }
        throw KernelProblem.invalid("Некорректный запрос Mini App.");
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> onProblem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
