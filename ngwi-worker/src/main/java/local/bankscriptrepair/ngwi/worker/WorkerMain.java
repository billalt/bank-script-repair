package local.bankscriptrepair.ngwi.worker;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import local.bankscriptrepair.ngwi.worker.execution.WorkerExecution;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket.Endpoint;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket.Timeouts;

/** Standalone entry point for one privately bootstrapped exchange. */
public final class WorkerMain {
    private static final int BOOTSTRAP_VERSION = 1;
    static final int CONTAINER_BOOTSTRAP = 2;
    private static final int FAILED_EXCHANGE = 2;
    private static final Timeouts TIMEOUTS = new Timeouts(
            Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(10));

    private WorkerMain() {
    }

    public static void main(String[] args) {
        // The launcher also discards OS stdout/stderr for native child processes.
        var discard = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(discard);
        System.setErr(discard);
        if (args.length != 0) {
            System.exit(FAILED_EXCHANGE);
        }
        try {
            Bootstrap bootstrap = readBootstrap();
            var execution = new WorkerExecution(bootstrap.runDirectory(), bootstrap.chromium(), bootstrap.container());
            WorkerSocket.respond(bootstrap.endpoint(), new WorkerProtocol(), TIMEOUTS, execution::execute);
        } catch (IOException | RuntimeException | LinkageError error) {
            System.exit(FAILED_EXCHANGE);
        }
    }

    private static Bootstrap readBootstrap() throws IOException {
        try (var input = new DataInputStream(System.in)) {
            int version = input.readUnsignedByte();
            if (version != BOOTSTRAP_VERSION && version != CONTAINER_BOOTSTRAP) {
                throw new IOException("Invalid worker bootstrap");
            }
            var endpoint = new Endpoint(Path.of(input.readUTF()), input.readUTF());
            var runDirectory = Path.of(input.readUTF());
            var chromium = Path.of(input.readUTF());
            if (input.read() != -1 || !isCanonical(runDirectory) || !Files.isDirectory(runDirectory)
                    || !Files.getPosixFilePermissions(runDirectory).equals(PosixFilePermissions.fromString("rwx------"))
                    || !isCanonical(chromium) || !Files.isRegularFile(chromium) || !Files.isExecutable(chromium)) {
                throw new IOException("Invalid worker bootstrap");
            }
            return new Bootstrap(endpoint, runDirectory, chromium, version == CONTAINER_BOOTSTRAP);
        }
    }

    private static boolean isCanonical(Path path) throws IOException {
        return path.isAbsolute() && path.equals(path.toRealPath());
    }

    private record Bootstrap(Endpoint endpoint, Path runDirectory, Path chromium, boolean container) {
    }
}
