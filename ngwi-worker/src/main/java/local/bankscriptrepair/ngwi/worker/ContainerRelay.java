package local.bankscriptrepair.ngwi.worker;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket;

/** The container's attached streams carry one frame in each direction. */
public final class ContainerRelay {
    private static final Duration TRANSPORT_LIMIT = Duration.ofMinutes(2);
    private static final Path BUNDLE = Path.of("/bundle");

    private ContainerRelay() {}

    public static void main(String[] args) {
        try {
            if (args.length != 1) {
                throw new IOException("Invalid container configuration");
            }
            relay(Path.of(args[0]).toRealPath());
        } catch (IOException | RuntimeException | LinkageError error) {
            System.exit(2);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            System.exit(2);
        }
    }

    private static void relay(Path chromium) throws IOException, InterruptedException {
        var codec = new WorkerProtocol();
        var request = codec.readRequest(System.in);
        if (!BUNDLE.toString().equals(request.bundleLocation())) {
            throw new IOException("Invalid container bundle path");
        }

        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        var runDirectory = Files.createTempDirectory(Path.of("/tmp"), "run-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try (var socket = WorkerSocket.open()) {
            var builder = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                    WorkerMain.class.getName())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().remove("PLAYWRIGHT_DRIVER_DIR");
            var worker = builder.start();
            try (var bootstrap = new DataOutputStream(worker.getOutputStream())) {
                bootstrap.writeByte(WorkerMain.CONTAINER_BOOTSTRAP);
                bootstrap.writeUTF(socket.endpoint().socketPath().toString());
                bootstrap.writeUTF(socket.endpoint().token());
                bootstrap.writeUTF(runDirectory.toRealPath().toString());
                bootstrap.writeUTF(chromium.toString());
            }
            var timeouts = new WorkerSocket.Timeouts(TRANSPORT_LIMIT, TRANSPORT_LIMIT, TRANSPORT_LIMIT);
            var result = socket.exchange(request, codec, timeouts);
            if (!worker.waitFor(4, TimeUnit.SECONDS) || worker.exitValue() != 0) {
                throw new IOException("Worker exit failed");
            }
            if (result.evidence() != null && SnapshotEvidence.decodeCaptures(request, result).isEmpty()
                    && SnapshotEvidence.decodeTrace(request, result) == null) {
                result = result.withEvidence(null);
            }
            codec.writeResult(System.out, result);
            System.out.flush();
            if (System.out.checkError()) {
                throw new IOException("Container result delivery failed");
            }
        }
    }
}
