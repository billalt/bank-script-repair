package local.bankscriptrepair.ngwi.supervision;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode;
import local.bankscriptrepair.ngwi.execution.RunOutcome;
import local.bankscriptrepair.ngwi.execution.RunRequest;
import local.bankscriptrepair.ngwi.execution.RunStatus;
import local.bankscriptrepair.ngwi.execution.ScriptFailure;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.registry.ScriptRegistration;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

import static local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode.*;
import static local.bankscriptrepair.ngwi.supervision.RunJournal.Phase.REMOVING;

/** In-process entry point for synchronous worker execution. */
public final class RunSupervisor implements AutoCloseable {
    public static final int DEFAULT_CAPACITY = 2;
    private static final Logger LOG = LoggerFactory.getLogger(RunSupervisor.class);
    private final BankScriptRegistry registry;
    private final DockerEngine docker;
    private final RunJournal journal;
    private final Map<UUID, RunJournal.Entry> records;
    private final String image;
    private final int capacity;
    private final Duration executionTimeout;
    private final Duration cleanupTimeout;
    private final Policy evidencePolicy;
    private final SnapshotSampler snapshotSampler;
    private final SnapshotDispatch snapshotDispatch;
    private final ArrayBlockingQueue<List<HtmlSnapshot>> evidenceInbox = new ArrayBlockingQueue<>(16);
    private final WorkerProtocol protocol = new WorkerProtocol();
    private final Object gate = new Object();
    private final Map<UUID, Thread> active = new HashMap<>();
    private final ScheduledExecutorService recovery = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ngwi-container-recovery").factory());
    private UUID recoveryCursor;
    private boolean recovering;
    private boolean closed;
    private boolean journalClosed;

    public record Configuration(Path dockerExecutable, Path dockerSocket, Path seccompProfile, String network,
                                String imageId, Path journalDirectory, int capacity,
                                Duration executionTimeout, Duration cleanupTimeout, ResourceLimits resources) {
        public Configuration {
            if (capacity < 1) {
                throw new IllegalArgumentException("Admission capacity must be positive");
            }
            Objects.requireNonNull(resources, "resources");
        }

        public Configuration(Path dockerExecutable, Path dockerSocket, Path seccompProfile, String network,
                             String imageId, Path journalDirectory, Duration executionTimeout, Duration cleanupTimeout) {
            this(dockerExecutable, dockerSocket, seccompProfile, network, imageId, journalDirectory,
                    DEFAULT_CAPACITY, executionTimeout, cleanupTimeout);
        }

        public Configuration(Path dockerExecutable, Path dockerSocket, Path seccompProfile, String network,
                             String imageId, Path journalDirectory, int capacity,
                             Duration executionTimeout, Duration cleanupTimeout) {
            this(dockerExecutable, dockerSocket, seccompProfile, network, imageId, journalDirectory,
                    capacity, executionTimeout, cleanupTimeout, ResourceLimits.DEFAULT);
        }
    }

    public record ResourceLimits(int memoryMiB, BigDecimal cpus, int pids, int sharedMemoryMiB) {
        private static final BigDecimal MIN_CPUS = new BigDecimal("0.01");
        private static final BigDecimal MAX_CPUS = BigDecimal.valueOf(Long.MAX_VALUE, 9);
        // Docker converts --cpus to whole microseconds in a 100 ms CFS period.
        private static final int CPU_QUOTA_SCALE = 5;
        public static final ResourceLimits DEFAULT = new ResourceLimits(1536, BigDecimal.valueOf(2), 256, 128);

        public ResourceLimits {
            if (memoryMiB < 6 || pids < 1 || sharedMemoryMiB < 1 || sharedMemoryMiB > memoryMiB) {
                throw new IllegalArgumentException("Invalid Docker memory, PID, or shared memory limit");
            }
            if (cpus == null || cpus.compareTo(MIN_CPUS) < 0 || cpus.compareTo(MAX_CPUS) > 0
                    || cpus.stripTrailingZeros().scale() > CPU_QUOTA_SCALE) {
                throw new IllegalArgumentException("Invalid Docker CPU limit");
            }
            cpus = cpus.stripTrailingZeros();
        }
    }

    public RunSupervisor(BankScriptRegistry registry, Configuration config) throws IOException {
        this(registry, config, null, (SnapshotSampler) null);
    }

    public RunSupervisor(BankScriptRegistry registry, Configuration config, Policy evidence,
                         Duration successInterval) throws IOException {
        this(registry, config, evidence,
                evidence == null ? null : new InMemorySnapshotSampler(successInterval, 4096, System::nanoTime));
    }

    public static RunSupervisor withSampler(BankScriptRegistry registry, Configuration config, Policy evidence,
                                            SnapshotSampler sampler) throws IOException {
        return new RunSupervisor(registry, config, evidence, sampler);
    }

    private RunSupervisor(BankScriptRegistry registry, Configuration config, Policy evidence,
                          SnapshotSampler sampler) throws IOException {
        this(registry, config, evidence, sampler, null);
    }

    public static RunSupervisor withStorage(BankScriptRegistry registry, Configuration config, Policy evidence,
                                             Duration successInterval, SnapshotSampler sampler,
                                             SnapshotStorageDelivery storage) throws IOException {
        Objects.requireNonNull(storage);
        return new RunSupervisor(registry, config, evidence,
                sampler == null ? new InMemorySnapshotSampler(successInterval, 4096, System::nanoTime) : sampler,
                (captures, reservations) -> storage.offer(captures, reservations) ? reservations.keySet() : Set.of());
    }

    public static RunSupervisor withKafka(BankScriptRegistry registry, Configuration config, Policy evidence,
                                           RedisSnapshotSampler sampler, SnapshotKafkaDelivery kafka) throws IOException {
        return new RunSupervisor(registry, config, evidence, sampler, kafka);
    }

    private RunSupervisor(BankScriptRegistry registry, Configuration config, Policy evidence,
                          SnapshotSampler sampler, SnapshotDispatch dispatch) throws IOException {
        this(registry, new DockerCli(config.dockerExecutable(), config.dockerSocket(), config.seccompProfile(),
                config.network(), config.journalDirectory(), config.resources()), config.imageId(),
                config.journalDirectory(), config.capacity(), config.executionTimeout(), config.cleanupTimeout(),
                evidence, sampler, dispatch);
    }

    RunSupervisor(BankScriptRegistry registry, DockerEngine docker, String image, Path journalDirectory, int capacity,
                  Duration executionTimeout, Duration cleanupTimeout) throws IOException {
        this(registry, docker, image, journalDirectory, capacity, executionTimeout, cleanupTimeout, null, null);
    }

    RunSupervisor(BankScriptRegistry registry, DockerEngine docker, String image, Path journalDirectory, int capacity,
                  Duration executionTimeout, Duration cleanupTimeout, Policy evidence, SnapshotSampler sampler)
            throws IOException {
        this(registry, docker, image, journalDirectory, capacity, executionTimeout, cleanupTimeout, evidence, sampler, null);
    }

    private RunSupervisor(BankScriptRegistry registry, DockerEngine docker, String image, Path journalDirectory, int capacity,
                          Duration executionTimeout, Duration cleanupTimeout, Policy evidence, SnapshotSampler sampler,
                          SnapshotDispatch dispatch) throws IOException {
        this.registry = Objects.requireNonNull(registry);
        this.docker = Objects.requireNonNull(docker);
        if (image == null || !image.matches("sha256:[0-9a-f]{64}") || capacity < 1) {
            throw new IllegalArgumentException("Expected a pinned image ID and positive capacity");
        }
        requireDuration(executionTimeout, Duration.ofMinutes(2));
        requireDuration(cleanupTimeout, Duration.ofMinutes(1));
        this.image = image;
        this.capacity = capacity;
        this.executionTimeout = executionTimeout;
        this.cleanupTimeout = cleanupTimeout;
        this.evidencePolicy = evidence;
        this.snapshotSampler = evidence == null ? null : Objects.requireNonNull(sampler);
        this.snapshotDispatch = dispatch;
        journal = new RunJournal(journalDirectory);
        try {
            records = new ConcurrentHashMap<>(journal.readAll());
            reconcile();
            recovery.scheduleWithFixedDelay(this::reconcile, 1, 1, TimeUnit.SECONDS);
        } catch (IOException | RuntimeException error) {
            recovery.shutdownNow();
            journal.close();
            throw error;
        }
    }

    /** In-process handoff only. The REST API does not expose HTML evidence. */
    public List<HtmlSnapshot> drainSnapshots() {
        var batches = new ArrayList<List<HtmlSnapshot>>();
        evidenceInbox.drainTo(batches);
        return batches.stream().flatMap(List::stream).toList();
    }

    /** Empty indicates that admission is closed or all capacity is reserved. */
    public Optional<RunOutcome> run(RunRequest request, BankScriptConfig config) {
        Objects.requireNonNull(config);
        return runUsing(request, registration -> config);
    }

    /** Resolves trusted bank settings only after admission has pinned a registration. */
    public Optional<RunOutcome> runUsing(RunRequest request, Function<ScriptRegistration, BankScriptConfig> config) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(config);
        UUID run = UUID.randomUUID();
        Deadline deadline;
        synchronized (gate) {
            long abandoned = records.keySet().stream().filter(id -> !active.containsKey(id)).count();
            if (closed || active.size() + abandoned >= capacity) {
                return Optional.empty();
            }
            deadline = Deadline.after(executionTimeout);
            active.put(run, Thread.currentThread());
        }
        try (var span = RepairTelemetry.anchorSpan("script.execute", "run", run, null);
             var evidence = new RunSnapshotDelivery(evidencePolicy, snapshotSampler, cleanupTimeout,
                evidenceInbox::offer, snapshotDispatch)) {
            ScriptRegistration registration = registry.resolve(request.bankId(), request.scriptVersion());
            span.identity(null, run);
            var result = execute(run, registration, Objects.requireNonNull(config.apply(registration)), deadline, evidence);
            span.outcome(result.status().name().equals("SUCCESS") ? "ok" : "failed");
            return Optional.of(result);
        } finally {
            synchronized (gate) {
                active.remove(run);
                releaseWhenIdle();
            }
        }
    }

    private RunOutcome execute(UUID run, ScriptRegistration registration, BankScriptConfig config, Deadline deadline,
                               RunSnapshotDelivery evidence) {
        InfrastructureFailureCode failure = WORKER_START_FAILED;
        WorkerResult result = null;
        WorkerRequest request = null;
        boolean timedOut = false;
        boolean interrupted = false;
        boolean verified = true;
        try {
            var identity = new ScriptIdentity(registration.bankId(), registration.scriptVersion(),
                    registration.artifactRevision(), registration.artifactDigest());
            request = new WorkerRequest(evidence.protocolVersion(), run, identity,
                    registration.implementationClass(), "/bundle", config);
            var frame = new ByteArrayOutputStream();
            protocol.writeRequest(frame, request);
            Path bundle = DockerCli.absolute(registration.bundleLocation().toRealPath());
            docker.verifyImage(image, deadline);
            String engine = docker.identity(deadline);
            deadline.remaining();
            var entry = journal.intent(run, engine, image);
            persist(entry);
            entry = entry.identified(docker.create(entry, bundle, deadline));
            persist(entry);
            requireEngine(entry, deadline);
            if (!owned(entry, deadline).state().equals("created")) {
                throw new IOException("Container already started");
            }
            failure = WORKER_EXITED_UNEXPECTEDLY;
            var planned = evidence.plan(request, deadline);
            if (planned != request) {
                try {
                    var evidenceFrame = new ByteArrayOutputStream();
                    protocol.writeRequest(evidenceFrame, planned);
                    frame = evidenceFrame;
                    request = planned;
                } catch (WorkerProtocolException optionalFailure) {
                    evidence.close();
                }
            }
            byte[] response;
            try {
                response = docker.exchange(entry.containerId(), frame.toByteArray(), deadline);
            } catch (IOException error) {
                if (wasOomKilled(entry, deadline.capped(Duration.ofSeconds(1)))) {
                    failure = WORKER_RESOURCE_EXHAUSTED;
                }
                throw error;
            }
            requireEngine(entry, deadline);
            var container = owned(entry, deadline);
            if (container.oomKilled()) {
                failure = WORKER_RESOURCE_EXHAUSTED;
            } else {
                if (!container.exited()) {
                    throw new IOException("Container did not exit");
                }
                failure = INVALID_WORKER_RESULT;
                result = decode(request, response);
                failure = null;
            }
        } catch (WorkerProtocolException error) {
            failure = INVALID_WORKER_RESULT;
        } catch (TimeoutException error) {
            timedOut = true;
        } catch (InterruptedException error) {
            interrupted = true;
        } catch (IOException | IllegalArgumentException error) {
            // Engine and file errors may include local paths or raw dependency output.
        } finally {
            interrupted |= Thread.interrupted();
            if (records.containsKey(run)) {
                Deadline cleanupDeadline = Deadline.after(cleanupTimeout);
                boolean normal = failure == null && !interrupted && !timedOut && !deadline.expired();
                verified = cleanup(run, normal ? cleanupDeadline.cappedBy(deadline) : cleanupDeadline);
                boolean cleanupInterrupted = Thread.interrupted();
                interrupted |= cleanupInterrupted;
                if (!verified && !cleanupDeadline.expired()
                        && (cleanupInterrupted || (normal && deadline.expired()))) {
                    // Continue an interrupted or deadline-capped attempt within the original cleanup budget.
                    verified = cleanup(run, cleanupDeadline);
                    interrupted |= Thread.interrupted();
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        Duration elapsed = deadline.elapsed();
        RunOutcome outcome;
        if (timedOut || deadline.expired()) {
            outcome = RunOutcome.timeout(run, registration, elapsed);
        } else if (!verified) {
            outcome = RunOutcome.infrastructureFailure(run, registration, elapsed, PROCESS_CLEANUP_FAILED);
        } else if (failure != null || interrupted) {
            outcome = RunOutcome.infrastructureFailure(run, registration, elapsed,
                    failure == null ? WORKER_EXITED_UNEXPECTEDLY : failure);
        } else {
            outcome = outcome(run, registration, elapsed, result);
            evidence.accept(request, result, deadline);
        }
        LOG.info("Worker completed run={} status={} elapsed={} failure={} cleanupVerified={}", run, outcome.status(),
                elapsed, outcome.scriptFailure() == null ? outcome.infrastructureFailure()
                        : outcome.scriptFailure().failureReason(), verified);
        return outcome;
    }

    private WorkerResult decode(WorkerRequest request, byte[] frame) throws IOException {
        var input = new ByteArrayInputStream(frame);
        WorkerResult result = protocol.readResult(input);
        if (input.read() != -1 || request.protocolVersion() != result.protocolVersion() || !request.runId().equals(result.runId()) || !request.script().equals(result.script())) {
            throw new IOException("Invalid result identity or trailing data");
        }
        return result;
    }

    private static RunOutcome outcome(UUID run, ScriptRegistration registration, Duration elapsed, WorkerResult result) {
        return switch (result.status()) {
            case SUCCESS -> RunOutcome.success(run, registration, elapsed, result.snapshot());
            case SCRIPT_FAILURE -> {
                var failure = result.scriptFailure();
                yield new RunOutcome(run, registration.bankId(), registration.scriptVersion(),
                        registration.artifactRevision(), registration.artifactDigest(), RunStatus.SCRIPT_FAILURE, elapsed,
                        null, new ScriptFailure(failure.operation(), failure.selector(), failure.failureReason(),
                                failure.safePagePath(), failure.cleanupFailures()), null);
            }
            case WORKER_FAILURE -> RunOutcome.infrastructureFailure(run, registration, elapsed,
                    switch (result.workerFailureCode()) {
                        case ARTIFACT_VERIFICATION_FAILED -> ARTIFACT_VERIFICATION_FAILED;
                        case SCRIPT_LOADING_FAILED -> SCRIPT_LOADING_FAILED;
                        case SCRIPT_EXECUTION_FAILED -> SCRIPT_EXECUTION_FAILED;
                        case CLEANUP_FAILED -> PROCESS_CLEANUP_FAILED;
                    });
        };
    }

    private void persist(RunJournal.Entry entry) throws IOException {
        journal.write(entry);
        records.put(entry.run(), entry);
    }

    private void requireEngine(RunJournal.Entry entry, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException {
        if (!entry.engine().equals(docker.identity(deadline))) {
            throw new IOException("Docker engine changed");
        }
    }

    private DockerEngine.Container owned(RunJournal.Entry entry, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException {
        return docker.find(entry, deadline).orElseThrow(() -> new IOException("Container ownership is uncertain"));
    }

    private boolean wasOomKilled(RunJournal.Entry entry, Deadline deadline) throws InterruptedException {
        try {
            requireEngine(entry, deadline);
            return owned(entry, deadline).oomKilled();
        } catch (IOException | TimeoutException error) {
            return false;
        }
    }

    private boolean cleanup(UUID run, Deadline deadline) {
        var entry = records.get(run);
        if (entry == null) {
            return true;
        }
        try {
            requireEngine(entry, deadline);
            var found = docker.find(entry, deadline);
            if (found.isEmpty()) {
                if (entry.phase() != REMOVING) {
                    return false;
                }
            } else {
                var container = found.orElseThrow();
                if (entry.containerId() == null) {
                    entry = entry.identified(container.id());
                    persist(entry);
                }
                if (!container.stopped()) {
                    try {
                        docker.stop(entry.containerId(), deadline);
                    } catch (IOException | TimeoutException error) {
                        // Recheck ownership below before attempting a forced stop.
                    }
                    requireEngine(entry, deadline);
                    if (!owned(entry, deadline).stopped()) {
                        docker.kill(entry.containerId(), deadline);
                    }
                    requireEngine(entry, deadline);
                    if (!owned(entry, deadline).stopped()) {
                        return false;
                    }
                }
                if (entry.phase() != REMOVING) {
                    entry = entry.removing();
                    persist(entry);
                }
                requireEngine(entry, deadline);
                if (!owned(entry, deadline).stopped()) {
                    return false;
                }
                docker.remove(entry.containerId(), deadline);
                requireEngine(entry, deadline);
                if (docker.find(entry, deadline).isPresent()) {
                    return false;
                }
            }
            journal.remove(run);
            records.remove(run);
            return true;
        } catch (IOException | TimeoutException error) {
            return false;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void reconcile() {
        List<UUID> abandoned;
        synchronized (gate) {
            if (closed || recovering) {
                return;
            }
            recovering = true;
            abandoned = records.keySet().stream().filter(run -> !active.containsKey(run)).sorted().toList();
        }
        try {
            Deadline deadline = Deadline.after(cleanupTimeout);
            int start = 0;
            while (start < abandoned.size() && recoveryCursor != null
                    && abandoned.get(start).compareTo(recoveryCursor) <= 0) {
                start++;
            }
            for (int offset = 0; offset < abandoned.size() && !deadline.expired()
                    && !Thread.currentThread().isInterrupted(); offset++) {
                UUID run = abandoned.get((start + offset) % abandoned.size());
                recoveryCursor = run;
                if (cleanup(run, deadline)) {
                    LOG.info("Recovered container run={}", run);
                }
            }
        } finally {
            synchronized (gate) {
                recovering = false;
                releaseWhenIdle();
            }
        }
    }

    @Override
    public void close() {
        boolean interrupted = false;
        Deadline deadline = Deadline.after(cleanupTimeout);
        synchronized (gate) {
            if (closed) {
                return;
            }
            closed = true;
            recovery.shutdownNow();
            active.values().forEach(Thread::interrupt);
            releaseWhenIdle();
            while (!journalClosed) {
                try {
                    TimeUnit.NANOSECONDS.timedWait(gate, deadline.remaining());
                } catch (TimeoutException error) {
                    // Keep the exclusive lease until the remaining owners leave.
                    break;
                } catch (InterruptedException error) {
                    interrupted = true;
                    break;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void releaseWhenIdle() {
        if (closed && !journalClosed && active.isEmpty() && !recovering) {
            try {
                journal.close();
            } catch (IOException error) {
                LOG.warn("Run journal lease close failed");
            }
            journalClosed = true;
        }
        gate.notifyAll();
    }

    private static void requireDuration(Duration duration, Duration max) {
        if (duration == null || duration.isZero() || duration.isNegative() || duration.compareTo(max) > 0) {
            throw new IllegalArgumentException("Invalid supervisor time budget");
        }
    }
}
