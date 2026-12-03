package local.bankscriptrepair.ngwi.worker.execution;

import java.io.IOException;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

/** Stages the launcher for one isolated worker. The supervisor owns the group record. */
final class ChromiumLauncher implements AutoCloseable {
    private static final String LAUNCHER = "ngwi.worker.chromium.launcher";
    private static final String EXECUTABLE = "ngwi.worker.chromium.executable";
    private static final String REGISTRATION = "ngwi.worker.chromium.registration";
    private static final String DRIVER_DIRECTORY = "playwright.driver.tmpdir";
    private static final int GROUP_CHECK_SECONDS = 3;
    private static final int MAX_PROCESS_TABLE_BYTES = 4 * 1024 * 1024;
    private final Path workspace;
    private final Path registration;
    private final boolean container;

    private ChromiumLauncher(Path workspace, Path registration, boolean container) {
        this.workspace = workspace;
        this.registration = registration;
        this.container = container;
    }

    static ChromiumLauncher prepare(Path directory, Path executable, boolean container) throws IOException {
        Path registration = directory.resolve("chromium.pgid");
        if (!container && !Files.notExists(registration, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Chromium registration already exists");
        }
        Path workspace = Files.createTempDirectory(directory, "playwright-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var launcher = new ChromiumLauncher(workspace, registration, container);
        try {
            Path script = Files.createFile(workspace.resolve("launch-chromium"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            try (var source = ChromiumLauncher.class.getResourceAsStream(
                    container ? "container-chromium.sh" : "chromium-launcher.sh");
                    var target = Files.newOutputStream(script)) {
                if (source == null) {
                    throw new IOException("Chromium launcher unavailable");
                }
                source.transferTo(target);
            }
            System.setProperty(DRIVER_DIRECTORY, workspace.toString());
            System.setProperty(EXECUTABLE, executable.toString());
            System.setProperty(REGISTRATION, registration.toString());
            System.setProperty(LAUNCHER, script.toString());
            return launcher;
        } catch (IOException | RuntimeException error) {
            launcher.close();
            throw error;
        }
    }

    @Override
    public void close() throws CleanupFailure {
        System.clearProperty(LAUNCHER);
        System.clearProperty(EXECUTABLE);
        System.clearProperty(REGISTRATION);
        System.clearProperty(DRIVER_DIRECTORY);
        try {
            // Playwright can return from close after warning that its native driver is still alive.
            if (ProcessHandle.current().descendants().anyMatch(ProcessHandle::isAlive) || (!container && groupStillAlive())) {
                throw new CleanupFailure();
            }
            try (var paths = Files.walk(workspace)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        } catch (IOException | RuntimeException error) {
            throw new CleanupFailure();
        }
    }

    private boolean groupStillAlive() throws IOException {
        if (Files.notExists(registration, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isRegularFile(registration, LinkOption.NOFOLLOW_LINKS)) {
            throw new CleanupFailure();
        }
        String record;
        try (var input = Files.newInputStream(registration, LinkOption.NOFOLLOW_LINKS)) {
            // A positive signed 32-bit process group ID and LF fit in at most 11 bytes.
            record = new String(input.readNBytes(12), StandardCharsets.US_ASCII);
        }
        if (!record.matches("[1-9][0-9]{0,9}\n")) {
            throw new CleanupFailure();
        }
        int group = Integer.parseInt(record.strip());
        if (group <= 1) {
            throw new CleanupFailure();
        }

        // Query group membership across the process table, including reparented processes.
        // A private file avoids blocking the helper on a full output pipe.
        Path snapshot = Files.createTempFile(workspace, "process-groups-", ".txt");
        try {
            captureProcessGroups(snapshot);
            byte[] bytes;
            try (var input = Files.newInputStream(snapshot)) {
                bytes = input.readNBytes(MAX_PROCESS_TABLE_BYTES + 1);
            }
            if (bytes.length == 0 || bytes.length > MAX_PROCESS_TABLE_BYTES || bytes[bytes.length - 1] != '\n') {
                throw new CleanupFailure();
            }
            for (String row : new String(bytes, StandardCharsets.US_ASCII).lines().toList()) {
                String[] fields = row.strip().split("\\s+");
                if (fields.length != 2 || fields[1].isEmpty()) {
                    throw new CleanupFailure();
                }
                if (Integer.parseInt(fields[0]) == group && fields[1].charAt(0) != 'Z') {
                    return true;
                }
            }
            return false;
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }

    private static void captureProcessGroups(Path snapshot) throws IOException {
        Process probe = new ProcessBuilder("/bin/ps", "-ax", "-o", "pgid=,state=")
                .redirectOutput(snapshot.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (!probe.waitFor(GROUP_CHECK_SECONDS, TimeUnit.SECONDS) || probe.exitValue() != 0) {
                throw new CleanupFailure();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CleanupFailure();
        } finally {
            if (probe.isAlive()) {
                probe.destroyForcibly();
            }
        }
    }

    static final class CleanupFailure extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;

        private CleanupFailure() {
            super("Chromium launcher cleanup failed");
        }
    }
}
