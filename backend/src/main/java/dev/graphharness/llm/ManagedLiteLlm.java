package dev.graphharness.llm;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
class ManagedLiteLlm {
    record Deployment(String alias, String providerModel, String apiKey) {
        @Override
        public String toString() {
            return alias;
        }
    }

    record Plan<T>(List<Deployment> deployments, T target) { }
    record Route<T>(Endpoint endpoint, T target) { }
    record Endpoint(URI baseUrl, String key) {
        @Override
        public String toString() {
            return baseUrl.toString();
        }
    }

    private record Configuration(String masterKey, List<Deployment> models, String tokenDirectory, String tokenKey) { }
    private record Worker(List<Deployment> deployments, LiteLlmProcess.Child child, Endpoint endpoint) { }

    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition stateChanged = lock.newCondition();
    private final LiteLlmProcess processes;
    private final LlmStore store;
    private final SecureRandom random = new SecureRandom();
    private Worker worker;
    private int activeCalls;
    private int pendingResets;

    ManagedLiteLlm(LiteLlmProcess processes, LlmStore store) {
        this.processes = processes;
        this.store = store;
    }

    <T, R> R withProxy(Supplier<Plan<T>> prepare, Function<Route<T>, R> run) {
        return withProxy(prepare, run, null);
    }

    <T,R> R withProxy(Supplier<Plan<T>> prepare, Function<Route<T>,R> run, Instant deadline) {
        Route<T> route = acquire(prepare,deadline);
        try {
            return run.apply(route);
        } finally {
            lock.lock();
            try {
                if (--activeCalls == 0) {
                    stateChanged.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private <T> Route<T> acquire(Supplier<Plan<T>> prepare, Instant deadline) {
        try {
            if (deadline == null) lock.lockInterruptibly();
            else if (!lock.tryLock(remainingMillis(deadline), TimeUnit.MILLISECONDS)) throw elapsed();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new LlmProblem(HttpStatus.CONFLICT, "cancelled", "Cancelled before dispatch.");
        }
        try {
            while (true) {
                if (deadline != null) remainingMillis(deadline);
                if (pendingResets == 0) {
                    var plan = prepare.get();
                    var deployments = ordered(plan.deployments());
                    if (readyFor(deployments)) {
                        activeCalls++;
                        return new Route<>(worker.endpoint(), plan.target());
                    }
                    if (activeCalls == 0) {
                        stop();
                        worker = start(deployments,deadline);
                        activeCalls++;
                        return new Route<>(worker.endpoint(), plan.target());
                    }
                }
                try {
                    if (deadline == null) stateChanged.await();
                    else stateChanged.await(remainingMillis(deadline), TimeUnit.MILLISECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new LlmProblem(HttpStatus.CONFLICT, "cancelled", "Cancelled before dispatch.");
                }
            }
        } finally {
            lock.unlock();
        }
    }

    void reset(Runnable change) {
        lock.lock();
        pendingResets++;
        try {
            while (activeCalls > 0) {
                stateChanged.awaitUninterruptibly();
            }
            stop();
            change.run();
        } finally {
            pendingResets--;
            stateChanged.signalAll();
            lock.unlock();
        }
    }

    @PreDestroy
    void close() {
        reset(() -> { });
    }

    private static List<Deployment> ordered(List<Deployment> deployments) {
        return deployments.stream().sorted(Comparator.comparing(Deployment::alias)).toList();
    }

    private boolean readyFor(List<Deployment> deployments) {
        return worker != null && worker.child().alive() && worker.deployments().equals(deployments);
    }

    private Worker start(List<Deployment> deployments, Instant deadline) {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String key = "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        var configuration = new Configuration(key, deployments, store.deviceDirectory().toString(), store.deviceKey());
        var child = processes.launch("proxy", configuration);
        var ready = new CompletableFuture<Integer>();
        child.readEvents(event -> {
            int port = event.path("port").intValue(0);
            if ("ready".equals(event.path("event").stringValue("")) && port > 0 && port <= 65535) {
                ready.complete(port);
            } else if ("error".equals(event.path("event").stringValue(""))) {
                ready.completeExceptionally(LiteLlmProcess.unavailable());
            }
        }, () -> ready.completeExceptionally(LiteLlmProcess.unavailable()));
        try {
            long wait = deadline == null ? 90000 : Math.min(90000, Math.max(1, Duration.between(Instant.now(),deadline).toMillis()));
            int port = ready.get(wait, TimeUnit.MILLISECONDS);
            return new Worker(deployments, child, new Endpoint(URI.create("http://127.0.0.1:" + port + "/v1/"), key));
        } catch (InterruptedException exception) {
            child.close();
            Thread.currentThread().interrupt();
            throw LiteLlmProcess.unavailable();
        } catch (TimeoutException exhausted) {
            child.close();
            if (deadline != null && !Instant.now().isBefore(deadline)) throw elapsed();
            throw LiteLlmProcess.unavailable();
        } catch (ExecutionException exception) {
            child.close();
            throw LiteLlmProcess.unavailable();
        }
    }

    private static long remainingMillis(Instant deadline) {
        long millis = Duration.between(Instant.now(), deadline).toMillis();
        if (millis < 1) throw elapsed();
        return millis;
    }

    private static LlmProblem elapsed() {
        return new LlmProblem(HttpStatus.GATEWAY_TIMEOUT, "deadline_before_dispatch", "Turn deadline elapsed.");
    }

    private void stop() {
        var previous = worker;
        worker = null;
        if (previous != null) {
            previous.child().close();
        }
    }
}
