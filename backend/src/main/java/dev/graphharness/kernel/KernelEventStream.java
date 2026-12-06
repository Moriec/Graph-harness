package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelModels.EventPage;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
final class KernelEventStream {
    private static final Logger LOG = LoggerFactory.getLogger(KernelEventStream.class);
    private static final long HEARTBEAT = TimeUnit.SECONDS.toNanos(5);

    private final KernelStore store;
    private final java.util.concurrent.ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    KernelEventStream(KernelStore store) {
        this.store = store;
    }

    SseEmitter open(String projectId, String cursor) {
        // Check the cursor before committing the stream response so clients can handle HTTP 410.
        EventPage initial = store.events(projectId, cursor);
        var emitter = new SseEmitter(30_000L);
        var task = streams.submit(() -> deliver(emitter, projectId, initial));
        emitter.onTimeout(emitter::complete);
        emitter.onError(error -> task.cancel(true));
        emitter.onCompletion(() -> task.cancel(true));
        return emitter;
    }

    private void deliver(SseEmitter emitter, String projectId, EventPage initial) {
        try {
            emitter.send(SseEmitter.event().comment("connected"));
            long lastSend = System.nanoTime();
            EventPage page = initial;
            while (!Thread.currentThread().isInterrupted()) {
                for (var event : page.events()) {
                    emitter.send(SseEmitter.event().id(event.cursor()).name(event.type())
                        .data(event, MediaType.APPLICATION_JSON));
                    lastSend = System.nanoTime();
                }
                if (page.events().isEmpty()) {
                    if (System.nanoTime() - lastSend >= HEARTBEAT) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                        lastSend = System.nanoTime();
                    }
                    Thread.sleep(200);
                }
                page = store.events(projectId, page.nextCursor());
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalStateException disconnected) {
            // The async servlet error notification completes a disconnected stream.
        } catch (KernelProblem problem) {
            try {
                emitter.send(SseEmitter.event().name("stream.error")
                    .data(new KernelController.Problem(problem.code, problem.getMessage()), MediaType.APPLICATION_JSON));
                emitter.complete();
            } catch (IOException | IllegalStateException disconnected) {
                // A disconnected client will reconnect with its last acknowledged cursor.
            }
        }
    }

    @PreDestroy
    void stop() {
        streams.shutdownNow();
        try {
            if (!streams.awaitTermination(12, TimeUnit.SECONDS)) {
                LOG.warn("Event streams are still stopping after cancellation");
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
