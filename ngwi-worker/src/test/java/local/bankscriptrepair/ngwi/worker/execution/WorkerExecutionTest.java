package local.bankscriptrepair.ngwi.worker.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class WorkerExecutionTest {
    @TempDir
    Path root;
    private Path staging;
    private WorkerExecution execution;

    @BeforeEach
    void setUp() throws IOException {
        staging = Files.createDirectory(root.toRealPath().resolve("stage"));
        execution = new WorkerExecution(staging, Path.of("/usr/bin/true"));
    }

    @Test
    void reportsLazyDependencyFailureAndRemovesStagedFiles() throws Exception {
        var request = packagedRequest(LazyDependencyScript.class);
        assertFailure(WorkerFailureCode.SCRIPT_EXECUTION_FAILED, execution.execute(request));
        assertEmptyStaging();
    }

    @Test
    void assertionFailureIsSanitizedAndEncodedAfterCleanup() throws Exception {
        var request = packagedRequest(AssertingScript.class);
        ClassLoader caller = Thread.currentThread().getContextClassLoader();

        WorkerResult result = execution.execute(request);

        assertFailure(WorkerFailureCode.SCRIPT_EXECUTION_FAILED, result);
        assertNull(result.scriptFailure());
        assertSame(caller, Thread.currentThread().getContextClassLoader());
        assertNull(System.getProperty("ngwi.worker.chromium.launcher"));
        assertEmptyStaging();

        var protocol = new WorkerProtocol();
        var frame = new ByteArrayOutputStream();
        protocol.writeResult(frame, result);
        assertEquals(result, protocol.readResult(new ByteArrayInputStream(frame.toByteArray())));
        String encoded = frame.toString(StandardCharsets.UTF_8);
        for (String value : List.of(request.config().username(), request.config().password(), "AssertionError",
                "assertion fixture", "stackTrace", "AssertingScript")) {
            assertFalse(encoded.contains(value));
            assertFalse(result.toString().contains(value));
        }
    }

    @Test
    void doesNotInvokeScriptControlledStackTraceMethods() {
        RuntimeException failure = new RuntimeException("synthetic-private-evidence") {
            @Override public StackTraceElement[] getStackTrace() {
                throw new AssertionError("Telemetry called an untrusted override");
            }
        };
        assertTrue(WorkerExecution.ownedFrames(failure, "test.Script").isEmpty());

        var known = new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, null,
                FailureReason.SELECTOR_MISMATCH, null);
        known.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("test.Script", "sensitiveMethod", "private.java", 37),
                new StackTraceElement("test.Unreviewed", "other", "private.java", 44)
        });
        var frames = WorkerExecution.ownedFrames(known, "test.Script");
        assertEquals(1, frames.size());
        assertEquals(37, frames.getFirst().line());
        assertFalse(frames.getFirst().toString().contains("private"));
        assertFalse(frames.getFirst().toString().contains("sensitiveMethod"));
    }

    @Test
    void fatalJvmErrorEscapesExecutionAfterCleanup() throws Exception {
        var request = packagedRequest(FatalErrorScript.class);
        ClassLoader caller = Thread.currentThread().getContextClassLoader();

        assertThrows(OutOfMemoryError.class, () -> execution.execute(request));

        assertSame(caller, Thread.currentThread().getContextClassLoader());
        assertNull(System.getProperty("ngwi.worker.chromium.launcher"));
        assertEmptyStaging();
    }

    @Test
    void rejectsNullSnapshot() throws Exception {
        assertFailure(WorkerFailureCode.SCRIPT_EXECUTION_FAILED, execution.execute(packagedRequest(NullScript.class)));
    }

    @ParameterizedTest(name = "selector case {index}")
    @MethodSource("diagnosticSelectors")
    void preservesScriptFailureAcrossExecutionAndProtocolRoundTrip(String selector, String expectedSelector)
            throws Exception {
        var request = packagedRequest(SelectorFailureScript.class, selector);
        WorkerResult result = execution.execute(request);

        var protocol = new WorkerProtocol();
        var frame = new ByteArrayOutputStream();
        protocol.writeResult(frame, result);
        WorkerResult decoded = protocol.readResult(new ByteArrayInputStream(frame.toByteArray()));

        assertEquals(result, decoded);
        assertEquals(WorkerResult.Status.SCRIPT_FAILURE, decoded.status(), decoded::toString);
        assertEquals(request.runId(), decoded.runId());
        assertEquals(request.script(), decoded.script());
        assertNull(decoded.snapshot());
        assertNull(decoded.workerFailureCode());

        var failure = decoded.scriptFailure();
        assertEquals(BankOperation.LOGIN, failure.operation());
        assertEquals(FailureReason.SELECTOR_MISMATCH, failure.failureReason());
        assertEquals("/login", failure.safePagePath());
        assertEquals(List.of(CleanupResource.PAGE, CleanupResource.BROWSER), failure.cleanupFailures());
        assertEquals(expectedSelector, failure.selector());

        String encoded = frame.toString(StandardCharsets.UTF_8);
        if (expectedSelector == null) {
            assertFalse(encoded.contains(selector));
            assertFalse(encoded.contains("\"selector\""));
        }
        assertFalse(encoded.contains(request.config().password()));
        assertFalse(encoded.contains("stackTrace"));
    }

    private static Stream<Arguments> diagnosticSelectors() {
        return Stream.of(Arguments.of("#loginForm", "#loginForm"),
                Arguments.of(":scope > tbody", ":scope > tbody"),
                Arguments.of("form [name=username]", null),
                Arguments.of("form [value=" + UUID.randomUUID() + "]", null),
                Arguments.of("#" + "a".repeat(256), null));
    }

    @Test
    void cleanupFailurePreventsSuccessfulSnapshotFromEscaping() throws Exception {
        var request = packagedRequest(CleanupFailureScript.class);
        try {
            assertFailure(WorkerFailureCode.CLEANUP_FAILED, execution.execute(request));
            try (var children = Files.list(staging)) {
                assertFalse(children.anyMatch(path -> path.getFileName().toString().startsWith("verified-")));
            }
            assertNull(System.getProperty("ngwi.worker.chromium.launcher"));
        } finally {
            try (var children = Files.list(staging)) {
                for (Path workspace : children.toList()) {
                    Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("rwx------"));
                }
            }
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void reportsCleanupFailureForReparentedGroupMemberAfterLeaderExits() throws Exception {
        Process leader = startDetachedGroup("""
                import os, time
                os.setsid()
                child = os.fork()
                if child == 0:
                    os.close(1)
                    time.sleep(20)  # Failsafe if the test JVM exits before cleanup.
                    os._exit(0)
                print(child, flush=True)
                os._exit(0)
                """);
        ProcessHandle member = null;
        try {
            assertTrue(leader.waitFor(5, TimeUnit.SECONDS), "Group leader did not exit");
            assertEquals(0, leader.exitValue());
            try (var output = leader.getInputStream()) {
                long memberPid = Long.parseLong(new String(output.readNBytes(32), StandardCharsets.US_ASCII).strip());
                member = ProcessHandle.of(memberPid).orElseThrow();
                assertTrue(member.isAlive(), "The fixture group member must outlive its leader");
                assertFalse(ProcessHandle.current().descendants().anyMatch(member::equals),
                        "The fixture member must have been reparented");
            }

            WorkerRequest request = packagedRequest(RegisteredGroupScript.class, leader.pid() + "\n");
            assertFailure(WorkerFailureCode.CLEANUP_FAILED, execution.execute(request));
            assertTrue(member.isAlive(), "Verification must leave the group member alone");
        } finally {
            if (leader.isAlive()) {
                leader.destroyForcibly();
                assertTrue(leader.waitFor(5, TimeUnit.SECONDS));
            }
            if (member != null && member.isAlive()) {
                member.destroyForcibly();
                member.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void returnsSnapshotAfterRegisteredGroupHasExited() throws Exception {
        Process leader = startDetachedGroup("import os; os.setsid()");
        try {
            assertTrue(leader.waitFor(5, TimeUnit.SECONDS), "Group leader did not exit");
            assertEquals(0, leader.exitValue());

            WorkerRequest request = packagedRequest(RegisteredGroupScript.class, leader.pid() + "\n");
            WorkerResult result = execution.execute(request);
            assertEquals(WorkerResult.Status.SUCCESS, result.status(), result::toString);
            assertEquals(BigDecimal.ZERO, result.snapshot().totalBalance());
            try (var children = Files.list(staging)) {
                assertEquals(List.of(staging.resolve("chromium.pgid")), children.toList());
            }
        } finally {
            if (leader.isAlive()) {
                leader.destroyForcibly();
                assertTrue(leader.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void reportsSanitizedCleanupFailureWhenGroupCannotBeVerified() throws Exception {
        String invalidRecord = UUID.randomUUID() + "\n";
        WorkerRequest request = packagedRequest(RegisteredGroupScript.class, invalidRecord);

        WorkerResult result = execution.execute(request);

        assertFailure(WorkerFailureCode.CLEANUP_FAILED, result);
        assertNull(result.scriptFailure());
        assertFalse(result.toString().contains(invalidRecord.strip()));
    }

    private static Process startDetachedGroup(String python) throws IOException {
        return new ProcessBuilder("/usr/bin/python3", "-c", python)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    private WorkerRequest packagedRequest(Class<? extends BankScript> implementation) throws Exception {
        return packagedRequest(implementation, UUID.randomUUID().toString());
    }

    private WorkerRequest packagedRequest(Class<? extends BankScript> implementation, String username) throws Exception {
        Path directory = Files.createDirectory(root.toRealPath().resolve("bundle"));
        Path jar = directory.resolve("script.jar");
        String name = implementation.getName().replace('.', '/') + ".class";
        try (var source = implementation.getClassLoader().getResourceAsStream(name);
                var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry(name));
            source.transferTo(output);
        }
        Path manifest = Files.writeString(directory.resolve("bundle.sha256"), sha256(jar) + "  script.jar\n");
        var identity = new ScriptIdentity("mock-bank", "v1", "r1", sha256(manifest));
        Duration timeout = Duration.ofSeconds(1);
        var config = new BankScriptConfig(URI.create("http://127.0.0.1:8081"), username,
                UUID.randomUUID().toString(), timeout, timeout, timeout);
        return new WorkerRequest(WorkerRequest.PROTOCOL_VERSION, UUID.randomUUID(), identity,
                implementation.getName(), directory.toString(), config);
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private void assertEmptyStaging() throws IOException {
        try (var children = Files.list(staging)) {
            assertEquals(0, children.count());
        }
    }

    private static void assertFailure(WorkerFailureCode code, WorkerResult result) {
        assertEquals(WorkerResult.Status.WORKER_FAILURE, result.status(), result::toString);
        assertEquals(code, result.workerFailureCode());
        assertNull(result.snapshot());
    }

    public static final class LazyDependencyScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            return MissingDependency.snapshot();
        }
    }

    public static final class MissingDependency {
        public static BankSnapshot snapshot() {
            throw new AssertionError("This class is intentionally absent from the test JAR");
        }
    }

    public static final class AssertingScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            throw new AssertionError("assertion fixture " + config.username() + " " + config.password());
        }
    }

    public static final class FatalErrorScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            // Exercise the boundary without exhausting the test JVM's heap.
            throw new OutOfMemoryError("synthetic JVM error");
        }
    }

    public static final class NullScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            return null;
        }
    }

    public static final class SelectorFailureScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) throws BankScriptException {
            var failure = new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, config.username(),
                    FailureReason.SELECTOR_MISMATCH, "/login");
            failure.recordCleanupFailure(CleanupResource.PAGE);
            failure.recordCleanupFailure(CleanupResource.BROWSER);
            throw failure;
        }
    }

    public static final class RegisteredGroupScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            Path registration = Path.of(System.getProperty("ngwi.worker.chromium.registration"));
            try {
                Files.writeString(registration, config.username());
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            return new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of());
        }
    }

    public static final class CleanupFailureScript implements BankScript {
        @Override
        public BankSnapshot run(BankScriptConfig config) {
            Path wrapper = Path.of(System.getProperty("ngwi.worker.chromium.launcher"));
            try {
                Files.setPosixFilePermissions(wrapper.getParent(), PosixFilePermissions.fromString("r-x------"));
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            return new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of());
        }
    }
}
