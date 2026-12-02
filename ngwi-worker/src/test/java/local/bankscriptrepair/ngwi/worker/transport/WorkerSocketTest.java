package local.bankscriptrepair.ngwi.worker.transport;

import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.CONNECTION_TIMEOUT;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.INCOMPLETE_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.INVALID_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.READ_TIMEOUT;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.RUN_ID_MISMATCH;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.SCRIPT_IDENTITY_MISMATCH;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.UNEXPECTED_CONNECTION;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.WRITE_TIMEOUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket.Endpoint;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket.Timeouts;
import local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WorkerSocketTest {
    private static final WorkerProtocol PROTOCOL = new WorkerProtocol();
    private static final Duration NORMAL = Duration.ofSeconds(5);
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final Timeouts NORMAL_TIMEOUTS = new Timeouts(NORMAL, NORMAL, NORMAL);
    private static final String PASSWORD = UUID.randomUUID().toString();

    @Test
    void exchangesAndCleansUpWithOwnerOnlyDirectory() throws Exception {
        var request = request(PASSWORD);
        try (var server = WorkerSocket.open()) {
            Path socketPath = server.endpoint().socketPath();
            assertEquals(PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(socketPath.getParent()));
            assertTrue(Files.exists(socketPath));
            assertFalse(server.endpoint().toString().contains(server.endpoint().token()));

            var worker = new FutureTask<Void>(() -> {
                WorkerSocket.respond(server.endpoint(), PROTOCOL, NORMAL_TIMEOUTS, received -> {
                    assertEquals(request, received);
                    assertTrue(PASSWORD.equals(received.config().password()));
                    return result(received);
                });
                return null;
            });
            Thread.startVirtualThread(worker);
            try {
                assertEquals(result(request), server.exchange(request, PROTOCOL, NORMAL_TIMEOUTS));
                worker.get(5, TimeUnit.SECONDS);
                assertRemoved(server.endpoint());
            } finally {
                worker.cancel(true);
            }
        }
    }

    @Test
    void exchangesBetweenSeparateJavaProcesses() throws Exception {
        var request = request(PASSWORD);
        try (var server = WorkerSocket.open()) {
            var worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    SocketPeerMain.class.getName())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                try (var bootstrap = new DataOutputStream(worker.getOutputStream())) {
                    bootstrap.writeUTF(server.endpoint().socketPath().toString());
                    bootstrap.writeUTF(server.endpoint().token());
                }
                assertEquals(result(request), server.exchange(request, PROTOCOL, NORMAL_TIMEOUTS));
                assertTrue(worker.waitFor(5, TimeUnit.SECONDS), "Peer did not exit");
                assertEquals(0, worker.exitValue());
                assertRemoved(server.endpoint());
            } finally {
                if (worker.isAlive()) {
                    worker.destroyForcibly();
                    assertTrue(worker.waitFor(3, TimeUnit.SECONDS), "Peer could not be stopped");
                }
            }
        }
    }

    @Test
    void timesOutAndRemovesSocketWithoutAConnection() throws Exception {
        try (var server = WorkerSocket.open()) {
            assertFailure(CONNECTION_TIMEOUT, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, new Timeouts(SHORT, NORMAL, NORMAL)));
        }
    }

    @Test
    void timesOutIfPeerNeverFinishesAuthentication() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            Channels.newOutputStream(peer).write(1);
            assertFailure(CONNECTION_TIMEOUT, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, new Timeouts(SHORT, NORMAL, NORMAL)));
            assertEquals(-1, Channels.newInputStream(peer).read());
        }
    }

    @Test
    void rejectsWrongTokenWithoutSendingRequest() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var wrongToken = HexFormat.of().parseHex(server.endpoint().token());
            wrongToken[0] ^= 1;
            Channels.newOutputStream(peer).write(wrongToken);
            assertFailure(UNEXPECTED_CONNECTION, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, NORMAL_TIMEOUTS));
            assertEquals(-1, Channels.newInputStream(peer).read());
        }
    }

    @Test
    void incompleteFrameStallsUntilReadDeadline() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var output = authenticate(peer, server.endpoint());
            output.writeInt(10);
            output.writeByte('{');
            assertFailure(READ_TIMEOUT, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, new Timeouts(NORMAL, SHORT, NORMAL)));
        }
    }

    @Test
    void largeRequestTimesOutWhenPeerDoesNotRead() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            authenticate(peer, server.endpoint());
            var largeRequest = request("x".repeat(4 * 1024 * 1024));
            assertFailure(WRITE_TIMEOUT, server, () -> server.exchange(largeRequest,
                    new WorkerProtocol(WorkerProtocol.MAX_MESSAGE_BYTES), new Timeouts(NORMAL, NORMAL, SHORT)));
        }
    }

    @Test
    void rejectsIncompleteFrameWhenPeerHalfCloses() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var output = authenticate(peer, server.endpoint());
            output.writeInt(10);
            output.writeByte('{');
            peer.shutdownOutput();
            assertFailure(INCOMPLETE_MESSAGE, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, NORMAL_TIMEOUTS));
        }
    }

    @Test
    void detectsDisconnectAfterCompleteRequest() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            authenticate(peer, server.endpoint());
            var worker = new FutureTask<Void>(() -> {
                var input = Channels.newInputStream(peer);
                PROTOCOL.readRequest(input);
                assertEquals(-1, input.read());
                peer.close();
                return null;
            });
            Thread.startVirtualThread(worker);
            try {
                assertFailure(INCOMPLETE_MESSAGE, server,
                        () -> server.exchange(request(PASSWORD), PROTOCOL, NORMAL_TIMEOUTS));
                worker.get(5, TimeUnit.SECONDS);
            } finally {
                worker.cancel(true);
            }
        }
    }

    @Test
    void rejectsMalformedResult() throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var output = authenticate(peer, server.endpoint());
            output.writeInt(1);
            output.writeByte('{');
            peer.shutdownOutput();
            assertFailure(INVALID_MESSAGE, server,
                    () -> server.exchange(request(PASSWORD), PROTOCOL, NORMAL_TIMEOUTS));
        }
    }

    @Test
    void rejectsAnExtraFrame() throws Exception {
        var request = request(PASSWORD);
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var output = authenticate(peer, server.endpoint());
            PROTOCOL.writeResult(output, result(request));
            PROTOCOL.writeResult(output, result(request));
            peer.shutdownOutput();
            assertFailure(INVALID_MESSAGE, server, () -> server.exchange(request, PROTOCOL, NORMAL_TIMEOUTS));
        }
    }

    @Test
    void rejectsMismatchedRunIdAndArtifactIdentity() throws Exception {
        var request = request(PASSWORD);
        rejectMismatchedResult(request, UUID.randomUUID(), request.script(), RUN_ID_MISMATCH);
        var other = new ScriptIdentity("mock-bank", "v1", "r2", "b".repeat(64));
        rejectMismatchedResult(request, request.runId(), other, SCRIPT_IDENTITY_MISMATCH);
    }

    @Test
    void closingUnusedListenerIsIdempotent() throws Exception {
        try (var server = WorkerSocket.open()) {
            server.close();
            server.close();
            assertRemoved(server.endpoint());
        }
    }

    @Test
    void rejectsInvalidTimeoutAndMacPathLength() {
        assertThrows(IllegalArgumentException.class, () -> new Timeouts(Duration.ZERO, NORMAL, NORMAL));
        assertThrows(IllegalArgumentException.class, () -> new Timeouts(NORMAL, Duration.ofMinutes(3), NORMAL));
        assertThrows(IllegalArgumentException.class,
                () -> new Endpoint(Path.of("/tmp/" + "é".repeat(50)), "0".repeat(64)));
    }

    private static void rejectMismatchedResult(WorkerRequest request, UUID runId, ScriptIdentity identity, Code code)
            throws Exception {
        try (var server = WorkerSocket.open(); var peer = connect(server.endpoint())) {
            var output = authenticate(peer, server.endpoint());
            PROTOCOL.writeResult(output, new WorkerResult(request.protocolVersion(), runId, identity,
                    WorkerResult.Status.WORKER_FAILURE, null, null, WorkerFailureCode.CLEANUP_FAILED));
            peer.shutdownOutput();
            assertFailure(code, server, () -> server.exchange(request, PROTOCOL, NORMAL_TIMEOUTS));
        }
    }

    private static SocketChannel connect(Endpoint endpoint) throws IOException {
        return SocketChannel.open(UnixDomainSocketAddress.of(endpoint.socketPath()));
    }

    private static DataOutputStream authenticate(SocketChannel peer, Endpoint endpoint) throws IOException {
        var output = new DataOutputStream(Channels.newOutputStream(peer));
        output.write(HexFormat.of().parseHex(endpoint.token()));
        return output;
    }

    private static WorkerRequest request(String password) {
        var identity = new ScriptIdentity("mock-bank", "v1", "r1", "a".repeat(64));
        var config = new BankScriptConfig(URI.create("http://127.0.0.1:8081"), UUID.randomUUID().toString(), password,
                NORMAL, NORMAL, NORMAL);
        return new WorkerRequest(WorkerRequest.PROTOCOL_VERSION, UUID.randomUUID(), identity,
                "example.MockScript", "/test/mock-bank/r1", config);
    }

    private static WorkerResult result(WorkerRequest request) {
        var snapshot = new BankSnapshot(new BigDecimal("0.00"), Currency.getInstance("USD"), List.of());
        return WorkerResult.success(request, snapshot);
    }

    private static void assertFailure(Code code, WorkerSocket server, Executable exchange) {
        var failure = assertThrows(WorkerTransportException.class, exchange);
        assertEquals(code, failure.code());
        assertNull(failure.getCause());
        assertEquals(code.name(), failure.getMessage());
        assertFalse(failure.toString().contains(server.endpoint().token()));
        assertFalse(failure.toString().contains(PASSWORD));
        assertRemoved(server.endpoint());
    }

    private static void assertRemoved(Endpoint endpoint) {
        assertFalse(Files.exists(endpoint.socketPath()));
        assertFalse(Files.exists(endpoint.socketPath().getParent()));
    }

    public static final class SocketPeerMain {
        public static void main(String[] args) throws IOException {
            var bootstrap = new DataInputStream(System.in);
            var endpoint = new Endpoint(Path.of(bootstrap.readUTF()), bootstrap.readUTF());
            WorkerSocket.respond(endpoint, PROTOCOL, NORMAL_TIMEOUTS, WorkerSocketTest::result);
        }
    }
}
