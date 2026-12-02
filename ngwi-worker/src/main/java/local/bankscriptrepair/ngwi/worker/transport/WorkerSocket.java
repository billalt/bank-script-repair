package local.bankscriptrepair.ngwi.worker.transport;

import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.CLEANUP_FAILED;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.CONNECTION_TIMEOUT;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.INCOMPLETE_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.INVALID_MESSAGE;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.IO_ERROR;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.READ_TIMEOUT;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.RESPONSE_FAILED;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.RUN_ID_MISMATCH;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.SCRIPT_IDENTITY_MISMATCH;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.UNEXPECTED_CONNECTION;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.WRITE_TIMEOUT;

import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocolException;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;
import local.bankscriptrepair.ngwi.worker.transport.SocketIo.Deadline;

/** A single-use supervisor listener and the worker-side counterpart for one private exchange. */
public final class WorkerSocket implements AutoCloseable {
    private static final int MAX_PATH_BYTES = 103;
    private static final int TOKEN_BYTES = 32;
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    /** Pass both values through a private bootstrap channel. The token is a one-run secret. */
    public record Endpoint(Path socketPath, String token) {
        public Endpoint {
            if (socketPath == null || socketPath.getFileSystem() != FileSystems.getDefault()
                    || !socketPath.isAbsolute() || !socketPath.equals(socketPath.normalize())
                    || socketPath.toString().getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) {
                throw new IllegalArgumentException("Invalid worker socket path");
            }
            if (token == null || !TOKEN.matcher(token).matches()) {
                throw new IllegalArgumentException("Invalid worker socket token");
            }
        }

        @Override
        public String toString() {
            return "Endpoint[redacted]";
        }
    }

    /** Connection includes peer authentication. Each frame gets its own read or write budget. */
    public record Timeouts(Duration connection, Duration read, Duration write) {
        private static final Duration MAX_TIMEOUT = Duration.ofMinutes(2);

        public Timeouts {
            validate(connection);
            validate(read);
            validate(write);
        }

        private static void validate(Duration timeout) {
            if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
                throw new IllegalArgumentException("Invalid worker socket timeout");
            }
        }
    }

    private final Path directory;
    private final Endpoint endpoint;
    private final ServerSocketChannel listener;
    private boolean closed;

    private WorkerSocket(Path directory, Endpoint endpoint, ServerSocketChannel listener) {
        this.directory = directory;
        this.endpoint = endpoint;
        this.listener = listener;
    }

    public static WorkerSocket open() throws WorkerTransportException {
        Path directory = null;
        Path socketPath = null;
        ServerSocketChannel listener = null;
        try {
            byte[] token = new byte[TOKEN_BYTES];
            RANDOM.nextBytes(token);
            directory = Files.createTempDirectory(Path.of("/tmp"), "ngwi-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            socketPath = directory.resolve("w.sock");
            Endpoint endpoint = new Endpoint(socketPath, HEX.formatHex(token));
            listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            listener.configureBlocking(false);
            listener.bind(UnixDomainSocketAddress.of(socketPath), 1);
            return new WorkerSocket(directory, endpoint, listener);
        } catch (IOException | UnsupportedOperationException error) {
            var failure = new WorkerTransportException(IO_ERROR);
            try {
                cleanup(listener, socketPath, directory);
            } catch (WorkerTransportException cleanupError) {
                failure.addSuppressed(cleanupError);
            }
            throw failure;
        }
    }

    public Endpoint endpoint() {
        return endpoint;
    }

    /** Accepts at most one peer and closes the listener and its files on return or failure. */
    public WorkerResult exchange(WorkerRequest request, WorkerProtocol protocol, Timeouts timeouts)
            throws WorkerTransportException {
        var connectionDeadline = new Deadline(timeouts.connection(), CONNECTION_TIMEOUT);
        try (this; var selector = Selector.open(); var channel = accept(selector, connectionDeadline)) {
            listener.close();
            channel.configureBlocking(false);
            var socket = new SocketIo(channel, selector);
            try {
                authenticate(socket, connectionDeadline);
                protocol.writeRequest(socket.output(new Deadline(timeouts.write(), WRITE_TIMEOUT)), request);
                channel.shutdownOutput();
                InputStream input = socket.input(new Deadline(timeouts.read(), READ_TIMEOUT));
                WorkerResult result = protocol.readResult(input);
                requireEndOfStream(input);
                verifyResult(request, result);
                return result;
            } catch (WorkerProtocolException error) {
                throw translateProtocolFailure(error, socket);
            }
        } catch (IOException error) {
            throw sanitize(error);
        }
    }

    private SocketChannel accept(Selector selector, Deadline deadline) throws IOException {
        while (true) {
            deadline.remainingNanos();
            SocketChannel channel = listener.accept();
            if (channel != null) {
                return channel;
            }
            deadline.await(listener, selector, SelectionKey.OP_ACCEPT);
        }
    }

    private void authenticate(SocketIo socket, Deadline connectionDeadline) throws IOException {
        byte[] token = socket.input(connectionDeadline).readNBytes(TOKEN_BYTES);
        if (!MessageDigest.isEqual(HEX.parseHex(endpoint.token()), token)) {
            throw new WorkerTransportException(UNEXPECTED_CONNECTION);
        }
    }

    /** Connects as the worker. The caller's response function runs outside the transport deadlines. */
    public static void respond(Endpoint endpoint, WorkerProtocol protocol, Timeouts timeouts,
            Function<WorkerRequest, WorkerResult> response) throws WorkerTransportException {
        try (var selector = Selector.open(); var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.configureBlocking(false);
            var deadline = new Deadline(timeouts.connection(), CONNECTION_TIMEOUT);
            connect(endpoint, channel, selector, deadline);
            var socket = new SocketIo(channel, selector);
            socket.output(deadline).write(HEX.parseHex(endpoint.token()));
            try {
                InputStream input = socket.input(new Deadline(timeouts.read(), READ_TIMEOUT));
                WorkerRequest request = protocol.readRequest(input);
                requireEndOfStream(input);
                WorkerResult result = produceResponse(response, request);
                verifyResult(request, result);
                protocol.writeResult(socket.output(new Deadline(timeouts.write(), WRITE_TIMEOUT)), result);
                channel.shutdownOutput();
            } catch (WorkerProtocolException error) {
                throw translateProtocolFailure(error, socket);
            }
        } catch (IOException error) {
            throw sanitize(error);
        }
    }

    private static WorkerResult produceResponse(Function<WorkerRequest, WorkerResult> response,
            WorkerRequest request) throws WorkerTransportException {
        try {
            return Objects.requireNonNull(response.apply(request));
        } catch (RuntimeException error) {
            throw new WorkerTransportException(RESPONSE_FAILED);
        }
    }

    private static WorkerTransportException translateProtocolFailure(WorkerProtocolException error, SocketIo socket) {
        if (socket.failure() != null) {
            return socket.failure();
        }
        var code = switch (error.code()) {
            case TRUNCATED_FRAME -> INCOMPLETE_MESSAGE;
            case IO_ERROR -> IO_ERROR;
            default -> INVALID_MESSAGE;
        };
        return new WorkerTransportException(code);
    }

    private static void connect(Endpoint endpoint, SocketChannel channel, Selector selector, Deadline deadline)
            throws IOException {
        deadline.remainingNanos();
        if (!channel.connect(UnixDomainSocketAddress.of(endpoint.socketPath()))) {
            do {
                deadline.await(channel, selector, SelectionKey.OP_CONNECT);
                deadline.remainingNanos();
            } while (!channel.finishConnect());
        }
    }

    private static void verifyResult(WorkerRequest request, WorkerResult result) throws WorkerTransportException {
        if (!request.runId().equals(result.runId())) {
            throw new WorkerTransportException(RUN_ID_MISMATCH);
        }
        if (!request.script().equals(result.script())) {
            throw new WorkerTransportException(SCRIPT_IDENTITY_MISMATCH);
        }
    }

    private static void requireEndOfStream(InputStream input) throws IOException {
        if (input.read() != -1) {
            throw new WorkerTransportException(INVALID_MESSAGE);
        }
    }

    @Override
    public void close() throws WorkerTransportException {
        if (!closed) {
            closed = true;
            cleanup(listener, endpoint.socketPath(), directory);
        }
    }

    private static void cleanup(ServerSocketChannel listener, Path socketPath, Path directory)
            throws WorkerTransportException {
        boolean failed = false;
        try {
            if (listener != null) {
                listener.close();
            }
        } catch (IOException error) {
            failed = true;
        }
        for (Path path : new Path[]{socketPath, directory}) {
            try {
                if (path != null) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException error) {
                failed = true;
            }
        }
        if (failed) {
            throw new WorkerTransportException(CLEANUP_FAILED);
        }
    }

    private static WorkerTransportException sanitize(IOException error) {
        var code = error instanceof WorkerTransportException transport ? transport.code() : IO_ERROR;
        var safe = new WorkerTransportException(code);
        for (Throwable suppressed : error.getSuppressed()) {
            safe.addSuppressed(new WorkerTransportException(CLEANUP_FAILED));
        }
        return safe;
    }
}
