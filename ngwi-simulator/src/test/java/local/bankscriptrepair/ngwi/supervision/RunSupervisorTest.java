package local.bankscriptrepair.ngwi.supervision;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.ngwi.execution.RunRequest;
import local.bankscriptrepair.ngwi.execution.RunStatus;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

import static local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode.*;
import static org.junit.jupiter.api.Assertions.*;

class RunSupervisorTest {
    private static final String IMAGE = "sha256:" + "1".repeat(64);
    private static final String ID = "2".repeat(64);
    private static final String ENGINE = "engine-test-1";
    private static final RunRequest REQUEST = new RunRequest("mock-bank", null);
    private static final BankScriptConfig CONFIG = new BankScriptConfig(URI.create("https://bank.test"),
            "synthetic-user", "synthetic-password", Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1));

    @TempDir Path temporary;
    private Path journal;
    private BankScriptRegistry registry;
    private Engine engine;

    @BeforeEach void setUp() throws IOException {
        journal = temporary.resolve("journal");
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Files.createDirectory(artifacts.resolve("bundle"));
        Path catalog = Files.writeString(temporary.resolve("catalog.json"), """
                {"banks":[{"bankId":"mock-bank","defaultVersion":"v1","scripts":[{
                "scriptVersion":"v1","implementationClass":"test.Script","artifactRevision":"r1",
                "bundleLocation":"bundle","artifactDigest":"%s"}]}]}
                """.formatted("0".repeat(64)));
        registry = new BankScriptRegistry(catalog, artifacts);
        engine = new Engine();
    }

    @Test void persistsBothCheckpointsAndRemovesBeforeReturningOutcome() throws IOException {
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            var result = supervisor.run(REQUEST, CONFIG).orElseThrow();
            assertEquals(ARTIFACT_VERIFICATION_FAILED, result.infrastructureFailure());
            assertEquals(Duration.ofSeconds(2).toNanos(),
                    engine.removeDeadline.expires() - engine.removeDeadline.started());
            assertTrue(engine.removed);
            assertEquals(0, records());
        }
    }

    @Test void earlyWorkerFailureStartsCleanupWithItsOwnBudget() throws IOException {
        engine.failExchange = true;
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            assertEquals(WORKER_EXITED_UNEXPECTEDLY,
                    supervisor.run(REQUEST, CONFIG).orElseThrow().infrastructureFailure());
            assertEquals(Duration.ofSeconds(2).toNanos(),
                    engine.stopDeadline.expires() - engine.stopDeadline.started());
            assertSame(engine.stopDeadline, engine.removeDeadline);
            assertEquals(0, records());
        }
    }

    @Test void rejectsInvalidResourceLimits() {
        var cpu = BigDecimal.valueOf(2);
        assertThrows(IllegalArgumentException.class, () -> new RunSupervisor.ResourceLimits(5, cpu, 32, 1));
        assertThrows(IllegalArgumentException.class, () -> new RunSupervisor.ResourceLimits(128, cpu, 0, 16));
        assertThrows(IllegalArgumentException.class, () -> new RunSupervisor.ResourceLimits(128, cpu, 32, 0));
        assertThrows(IllegalArgumentException.class, () -> new RunSupervisor.ResourceLimits(128, cpu, 32, 129));
        assertThrows(IllegalArgumentException.class,
                () -> new RunSupervisor.ResourceLimits(128, new BigDecimal("0.001"), 32, 16));
        assertThrows(IllegalArgumentException.class,
                () -> new RunSupervisor.ResourceLimits(128, new BigDecimal("1.000001"), 32, 16));
        assertDoesNotThrow(() -> new RunSupervisor.ResourceLimits(128, new BigDecimal("1.000010"), 32, 16));
        assertThrows(IllegalArgumentException.class, () -> new RunSupervisor.Configuration(null, null, null, null,
                IMAGE, journal, 0, Duration.ofSeconds(5), Duration.ofSeconds(2)));
    }

    @Test void verifiedOomOverridesBothAttachFailureAndACompleteWorkerFrame() throws IOException {
        engine.oomKilled = true;
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            engine.failExchange = true;
            var failedAttach = supervisor.run(REQUEST, CONFIG).orElseThrow();
            assertEquals(WORKER_RESOURCE_EXHAUSTED, failedAttach.infrastructureFailure());
            engine.failExchange = false;
            var completeFrame = supervisor.run(REQUEST, CONFIG).orElseThrow();
            assertEquals(WORKER_RESOURCE_EXHAUSTED, completeFrame.infrastructureFailure());
            assertNull(completeFrame.snapshot());
            assertEquals(0, records());
        }
    }

    @Test void oomDoesNotReleaseAdmissionCapacityWhileRemovalIsUnverified() throws Exception {
        engine.oomKilled = true;
        engine.failExchange = true;
        engine.failRemoval = true;
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            assertEquals(PROCESS_CLEANUP_FAILED, supervisor.run(REQUEST, CONFIG).orElseThrow().infrastructureFailure());
            assertEquals(1, records());
            assertTrue(supervisor.run(REQUEST, CONFIG).isEmpty());
            engine.failRemoval = false;
            await(() -> engine.removed && records() == 0);
            await(() -> supervisor.run(REQUEST, CONFIG).isPresent());
        }
    }

    @Test void verifiesResultIdentityAndRejectsTrailingBytes() throws IOException {
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            engine.trailing = true;
            assertEquals(INVALID_WORKER_RESULT, supervisor.run(REQUEST, CONFIG).orElseThrow().infrastructureFailure());
            engine.trailing = false;
            engine.wrongRun = true;
            assertEquals(INVALID_WORKER_RESULT, supervisor.run(REQUEST, CONFIG).orElseThrow().infrastructureFailure());
        }
    }

    @Test void timeoutUsesSameBudgetForCreateAndExchangeAndForcesCleanup() throws IOException {
        engine.blockOnExchange = true;
        engine.ignoreStop = true;
        try (var supervisor = supervisor(Duration.ofMillis(180))) {
            var outcome = supervisor.run(REQUEST, CONFIG).orElseThrow();
            assertEquals(RunStatus.TIMEOUT, outcome.status());
            assertNull(outcome.snapshot());
            assertTrue(engine.killed);
            assertTrue(engine.removed);
            assertEquals(0, records());
        }
    }

    @Test void lateCreationRemainsReservedAcrossRestartAndIsReconciled() throws Exception {
        engine.createLost = true;
        try (var supervisor = supervisor(Duration.ofSeconds(5))) {
            assertEquals(PROCESS_CLEANUP_FAILED, supervisor.run(REQUEST, CONFIG).orElseThrow().infrastructureFailure());
            assertTrue(supervisor.run(REQUEST, CONFIG).isEmpty());
            assertEquals(1, records());
        }
        try (var restarted = supervisor(Duration.ofSeconds(5))) {
            assertTrue(restarted.run(REQUEST, CONFIG).isEmpty());
            engine.state = "created";
            await(() -> engine.removed && records() == 0);
            engine.createLost = false;
            await(() -> restarted.run(REQUEST, CONFIG).isPresent());
        }
    }

    @Test void recoveryFailsClosedOnOutageAndChangedOwnership() throws Exception {
        try (var storage = new RunJournal(journal)) {
            storage.write(storage.intent(UUID.randomUUID(), ENGINE, IMAGE).identified(ID));
        }
        engine.state = "running";
        engine.offline = true;
        try (var restarted = supervisor(Duration.ofSeconds(5))) {
            assertTrue(restarted.run(REQUEST, CONFIG).isEmpty());
            engine.foreign = true;
            engine.offline = false;
            assertTrue(engine.engineCompared.await(2, TimeUnit.SECONDS));
            assertTrue(restarted.run(REQUEST, CONFIG).isEmpty());
            assertFalse(engine.stopped);
            engine.foreign = false;
            await(() -> engine.removed && records() == 0);
        }
    }

    @Test void knownRemovalIntentCanBeVerifiedAfterRestartButMissingIdentifiedContainerCannot() throws IOException {
        UUID known = UUID.randomUUID();
        UUID uncertain = UUID.randomUUID();
        try (var storage = new RunJournal(journal)) {
            storage.write(storage.intent(known, ENGINE, IMAGE).identified(ID).removing());
            storage.write(storage.intent(uncertain, ENGINE, IMAGE).identified(ID));
        }
        try (var ignored = supervisor(Duration.ofSeconds(5))) {
            assertFalse(Files.exists(journal.resolve(known + ".run")));
            assertTrue(Files.exists(journal.resolve(uncertain + ".run")));
        }
    }

    @Test void shutdownInterruptsActiveRunAndWaitsForCleanup() throws Exception {
        engine.blockOnExchange = true;
        var supervisor = supervisor(Duration.ofSeconds(5));
        var execution = new FutureTask<>(() -> supervisor.run(REQUEST, CONFIG).orElseThrow());
        Thread.startVirtualThread(execution);
        try {
            assertTrue(engine.exchangeStarted.await(2, TimeUnit.SECONDS));
            assertTrue(supervisor.run(REQUEST, CONFIG).isEmpty());
            assertThrows(IOException.class, () -> new RunJournal(journal));
            supervisor.close();
            assertEquals(WORKER_EXITED_UNEXPECTEDLY, execution.get(2, TimeUnit.SECONDS).infrastructureFailure());
            assertEquals(0, records());
            assertTrue(supervisor.run(REQUEST, CONFIG).isEmpty());
            try (var ignored = new RunJournal(journal)) {
                assertTrue(engine.removed);
            }
        } finally {
            supervisor.close();
        }
    }

    @Test void corruptJournalPreventsOpeningSupervisor() throws IOException {
        try (var ignored = new RunJournal(journal)) {
            Files.writeString(journal.resolve(UUID.randomUUID() + ".run"), "broken");
        }
        assertThrows(IOException.class, () -> supervisor(Duration.ofSeconds(1)));
    }

    @Test void reopeningUnderTheLeaseDiscardsOnlyUnpublishedJournalFiles() throws IOException {
        Path unpublished = journal.resolve("journal-123.part");
        Path other = journal.resolve("other.part");
        try (var storage = new RunJournal(journal)) {
            storage.write(storage.intent(UUID.randomUUID(), ENGINE, IMAGE).identified(ID));
            Files.writeString(unpublished, "interrupted publish");
            Files.writeString(other, "unrelated");
            assertThrows(IOException.class, () -> new RunJournal(journal));
            assertTrue(Files.exists(unpublished));
        }
        try (var storage = new RunJournal(journal)) {
            assertFalse(Files.exists(unpublished));
            assertEquals("unrelated", Files.readString(other));
            assertEquals(1, storage.readAll().size());
        }
    }

    private RunSupervisor supervisor(Duration timeout) throws IOException {
        return new RunSupervisor(registry, engine, IMAGE, journal, 1, timeout, Duration.ofSeconds(2));
    }

    private long records() throws IOException {
        try (var files = Files.list(journal)) {
            return files.filter(path -> path.toString().endsWith(".run")).count();
        }
    }

    private static void await(CheckedCondition condition) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(4).toNanos();
        while (!condition.done()) {
            assertTrue(System.nanoTime() < until, "Recovery did not settle");
            Thread.sleep(25);
        }
    }

    private interface CheckedCondition {
        boolean done() throws IOException;
    }

    private final class Engine implements DockerEngine {
        private final CountDownLatch exchangeStarted = new CountDownLatch(1);
        private final CountDownLatch engineCompared = new CountDownLatch(1);
        private volatile String state;
        private volatile boolean offline;
        private volatile boolean foreign;
        private volatile boolean removed;
        private boolean stopped;
        private boolean killed;
        private boolean ignoreStop;
        private boolean blockOnExchange;
        private boolean failExchange;
        private boolean oomKilled;
        private volatile boolean failRemoval;
        private boolean createLost;
        private boolean trailing;
        private boolean wrongRun;
        private Deadline executionDeadline;
        private Deadline stopDeadline;
        private Deadline removeDeadline;

        @Override public String identity(Deadline deadline) throws IOException {
            if (offline) throw new IOException();
            if (foreign) {
                engineCompared.countDown();
                return "foreign-engine";
            }
            return ENGINE;
        }

        @Override public void verifyImage(String image, Deadline deadline) {
            assertEquals(IMAGE, image);
            executionDeadline = deadline;
        }

        @Override public String create(RunJournal.Entry entry, Path bundle, Deadline deadline) throws IOException {
            assertSame(executionDeadline, deadline);
            String persisted = Files.readString(journal.resolve(entry.run() + ".run"));
            assertTrue(persisted.endsWith("-\nCREATING"));
            assertFalse(persisted.contains(CONFIG.password()));
            if (createLost) throw new IOException();
            state = "created";
            removed = false;
            return ID;
        }

        @Override public Optional<Container> find(RunJournal.Entry entry, Deadline deadline) {
            return Optional.ofNullable(state).map(value -> new Container(ID, value, oomKilled));
        }

        @Override public byte[] exchange(String id, byte[] frame, Deadline deadline)
                throws IOException, InterruptedException, TimeoutException {
            assertEquals(ID, id);
            assertSame(executionDeadline, deadline);
            var codec = new WorkerProtocol();
            var request = codec.readRequest(new ByteArrayInputStream(frame));
            assertTrue(Files.readString(journal.resolve(request.runId() + ".run")).endsWith(ID + "\nIDENTIFIED"));
            state = "running";
            exchangeStarted.countDown();
            if (failExchange) throw new IOException();
            if (blockOnExchange) {
                TimeUnit.NANOSECONDS.sleep(deadline.remaining());
                throw new TimeoutException();
            }
            state = "exited";
            var result = WorkerResult.workerFailure(request, WorkerResult.WorkerFailureCode.ARTIFACT_VERIFICATION_FAILED);
            if (wrongRun) {
                result = new WorkerResult(1, UUID.randomUUID(), result.script(), result.status(), null, null,
                        result.workerFailureCode());
            }
            var bytes = new ByteArrayOutputStream();
            codec.writeResult(bytes, result);
            return trailing ? Arrays.copyOf(bytes.toByteArray(), bytes.size() + 1) : bytes.toByteArray();
        }

        @Override public void stop(String id, Deadline deadline) {
            assertEquals(ID, id);
            stopDeadline = deadline;
            stopped = true;
            if (!ignoreStop) state = "exited";
        }

        @Override public void kill(String id, Deadline deadline) {
            assertEquals(ID, id);
            killed = true;
            state = "exited";
        }

        @Override public void remove(String id, Deadline deadline) throws IOException {
            assertEquals(ID, id);
            removeDeadline = deadline;
            assertTrue(new Container(id, state, oomKilled).stopped());
            if (failRemoval) throw new IOException();
            state = null;
            removed = true;
        }
    }
}
