package local.bankscriptrepair.ngwi.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket;

/** Teardown for the worker integration fixture. */
final class WorkerTestTeardown {
    private static final int TIMEOUT_SECONDS = 5;
    private static final int MAX_PROCESS_TABLE_BYTES = 4 * 1024 * 1024;
    // On macOS /bin/sh can dispatch to another system shell.
    private static final Set<String> LAUNCHER_INTERPRETERS = Set.of("/bin/sh", "/bin/bash", "/bin/dash", "/bin/zsh");

    private WorkerTestTeardown() {
    }

    static void close(Path directory, Path chromium, WorkerSocket socket, Process worker) throws Exception {
        close(directory, chromium, socket, worker, () -> {});
    }

    static void close(Path directory, Path chromium, WorkerSocket socket, Process worker,
            Cleanup afterInitialDiscovery) throws Exception {
        var owned = new LinkedHashMap<ProcessHandle, Ownership>();
        var failures = new ArrayList<Exception>();
        boolean interrupted = Thread.interrupted();
        try (socket; AutoCloseable files = () -> {
            if (worker != null && worker.isAlive()) {
                throw new IOException("Test run directory retained while the worker is alive");
            }
            verifyStopped(directory, chromium, owned);
            deleteRunDirectory(directory);
        }) {
            if (worker == null) {
                return;
            }
            try {
                attempt(failures, () -> remember(owned, worker.descendants().toList(), false));
                attempt(failures, () -> collectRegisteredGroup(directory, chromium, owned));
            } finally {
                attempt(failures, () -> stopWorker(worker, owned));
                attempt(failures, () -> remember(owned, workspaceProcesses(directory, chromium), true));
                try {
                    afterInitialDiscovery.run();
                } finally {
                    // Share the first stop budget with the rescan after the driver has stopped.
                    long stopDeadline = stopDeadline();
                    stopOwnedProcesses(directory, chromium, owned, failures, stopDeadline);
                    attempt(failures, () -> remember(owned, workspaceProcesses(directory, chromium), true));
                    stopOwnedProcesses(directory, chromium, owned, failures, stopDeadline);
                    // A launcher can publish the group record until it exits.
                    attempt(failures, () -> collectRegisteredGroup(directory, chromium, owned));
                    stopOwnedProcesses(directory, chromium, owned, failures, stopDeadline());
                }
            }
            if (!failures.isEmpty()) {
                Exception first = failures.getFirst();
                failures.stream().skip(1).forEach(first::addSuppressed);
                throw first;
            }
        } catch (InterruptedException error) {
            interrupted = true;
            throw error;
        } finally {
            if (interrupted || failures.stream().anyMatch(InterruptedException.class::isInstance)) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void stopWorker(Process worker, Map<ProcessHandle, Ownership> owned) throws Exception {
        if (!worker.isAlive()) {
            return;
        }
        try {
            remember(owned, worker.descendants().toList(), false);
            worker.destroy();
            if (worker.waitFor(2, TimeUnit.SECONDS)) {
                return;
            }
        } finally {
            if (worker.isAlive()) {
                worker.destroyForcibly();
                if (!worker.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("Test worker did not stop");
                }
            }
        }
    }

    private static void collectRegisteredGroup(Path directory, Path chromium,
            Map<ProcessHandle, Ownership> owned) throws Exception {
        Long group = registeredGroup(directory);
        if (group == null) {
            return;
        }
        List<ProcessHandle> members = groupMembers(directory, group);
        if (members.isEmpty()) {
            return;
        }
        if (members.contains(ProcessHandle.current())
                || members.stream().noneMatch(member -> verifiesGroupMember(directory, chromium, owned, member))) {
            throw new IOException("Could not verify ownership of the registered test process group");
        }
        // Chromium starts in a detached process group. Signal only captured process identities.
        remember(owned, members, false);
    }

    private static boolean verifiesGroupMember(Path directory, Path chromium, Map<ProcessHandle, Ownership> owned,
            ProcessHandle member) {
        var info = member.info();
        var prior = owned.get(member);
        return info.startInstant().isPresent() && ((prior != null && !prior.workspaceOnly() && prior.isSameProcess(info))
                || usesWorkspace(info, directory, chromium));
    }

    private static void remember(Map<ProcessHandle, Ownership> owned, List<ProcessHandle> processes,
            boolean workspaceOnly) {
        for (var process : processes) {
            var ownership = new Ownership(process.info().startInstant().orElse(null), workspaceOnly);
            owned.merge(process, ownership, (prior, current) ->
                    prior.workspaceOnly() && !current.workspaceOnly() && prior.started() != null
                            && prior.started().equals(current.started()) ? current : prior);
        }
    }

    private static Long registeredGroup(Path directory) throws IOException {
        Path record = directory.resolve("chromium.pgid");
        if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid test process group registration");
        }
        try (var input = Files.newInputStream(record, LinkOption.NOFOLLOW_LINKS)) {
            String value = new String(input.readNBytes(12), StandardCharsets.US_ASCII);
            if (value.matches("[1-9][0-9]{0,9}\n")) {
                long group = Long.parseLong(value.strip());
                if (group > 1 && group <= Integer.MAX_VALUE) {
                    return group;
                }
            }
        }
        throw new IOException("Invalid test process group registration");
    }

    private static boolean usesWorkspace(ProcessHandle.Info info, Path directory, Path chromium) {
        return usesWorkspace(info.command().orElse(""), info.arguments().orElseGet(() -> new String[0]),
                directory, chromium);
    }

    static boolean usesWorkspace(String command, String[] arguments, Path directory, Path chromium) {
        return isLauncher(command, directory)
                || (LAUNCHER_INTERPRETERS.contains(command) && arguments.length > 0 && isLauncher(arguments[0], directory))
                || isDriver(command, directory)
                || (command.equals(chromium.toString()) && usesRunProfile(arguments, directory));
    }

    private static boolean isLauncher(String value, Path directory) {
        Path path = absolutePath(value);
        return path != null && path.endsWith("launch-chromium") && isWorkspace(path.getParent(), directory)
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isDriver(String value, Path directory) {
        Path path = absolutePath(value);
        return path != null && path.endsWith("node")
                && path.getParent().getFileName() != null
                && path.getParent().getFileName().toString().startsWith("playwright-java-")
                && isWorkspace(path.getParent().getParent(), directory);
    }

    private static boolean usesRunProfile(String[] arguments, Path directory) {
        String option = "--user-data-dir=";
        var profiles = Arrays.stream(arguments).filter(argument -> argument.startsWith(option)).toList();
        if (profiles.size() != 1) {
            return false;
        }
        Path path = absolutePath(profiles.getFirst().substring(option.length()));
        return path != null && isWorkspace(path.getParent(), directory);
    }

    private static Path absolutePath(String value) {
        try {
            Path path = Path.of(value);
            return path.isAbsolute() && path.equals(path.normalize()) ? path : null;
        } catch (InvalidPathException error) {
            return null;
        }
    }

    private static boolean isWorkspace(Path path, Path directory) {
        return path != null && directory.equals(path.getParent())
                && path.getFileName().toString().startsWith("playwright-")
                && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static List<ProcessHandle> workspaceProcesses(Path directory, Path chromium) {
        ProcessHandle self = ProcessHandle.current();
        try (var processes = ProcessHandle.allProcesses()) {
            return processes.filter(process -> !self.equals(process) && process.isAlive())
                    .filter(process -> usesWorkspace(process.info(), directory, chromium)).toList();
        }
    }

    private static boolean hasLiveOwnedProcesses(Path directory, Path chromium,
            Map<ProcessHandle, Ownership> owned) {
        return owned.keySet().stream().anyMatch(ProcessHandle::isAlive)
                || !workspaceProcesses(directory, chromium).isEmpty();
    }

    static List<ProcessHandle> groupMembers(Path directory, long group) throws Exception {
        Path table = Files.createTempFile(directory, "test-groups-", ".txt");
        Instant snapshotStarted = Instant.now();
        try {
            var ps = new ProcessBuilder("/bin/ps", "-ax", "-o", "pid=,pgid=,state=")
                    .redirectOutput(table.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!ps.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) || ps.exitValue() != 0) {
                    throw new IOException("Test process group lookup failed");
                }
            } finally {
                if (ps.isAlive()) {
                    ps.destroyForcibly();
                }
            }
            try (var input = Files.newInputStream(table)) {
                byte[] bytes = input.readNBytes(MAX_PROCESS_TABLE_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_PROCESS_TABLE_BYTES || bytes[bytes.length - 1] != '\n') {
                    throw new IOException("Invalid test process table");
                }
                var members = new ArrayList<ProcessHandle>();
                for (String line : new String(bytes, StandardCharsets.US_ASCII).lines().toList()) {
                    String[] fields = line.strip().split("\\s+");
                    if (Long.parseLong(fields[1]) != group || fields[2].charAt(0) == 'Z') {
                        continue;
                    }
                    var process = ProcessHandle.of(Long.parseLong(fields[0])).filter(ProcessHandle::isAlive);
                    if (process.isPresent()) {
                        ProcessHandle member = process.get();
                        if (member.info().startInstant().filter(start -> !start.isAfter(snapshotStarted)).isEmpty()) {
                            if (member.isAlive()) {
                                throw new IOException("Test process identity changed during group lookup");
                            }
                            continue;
                        }
                        members.add(member);
                    }
                }
                return members;
            }
        } finally {
            Files.deleteIfExists(table);
        }
    }

    private static void stopOwnedProcesses(Path directory, Path chromium,
            Map<ProcessHandle, Ownership> owned, List<Exception> failures, long deadline) {
        for (var entry : owned.entrySet()) {
            attempt(failures, () -> {
                ProcessHandle process = entry.getKey();
                if (process.isAlive()) {
                    var info = process.info();
                    var ownership = entry.getValue();
                    if (!ownership.isSameProcess(info) || (ownership.workspaceOnly()
                            && !usesWorkspace(info, directory, chromium))) {
                        if (process.isAlive()) {
                            throw new IOException("Could not revalidate test process ownership");
                        }
                        return;
                    }
                    process.destroyForcibly();
                }
            });
        }
        attempt(failures, () -> CompletableFuture.allOf(owned.keySet().stream().map(ProcessHandle::onExit)
                .toArray(CompletableFuture<?>[]::new)).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
    }

    private static long stopDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    }

    private static void verifyStopped(Path directory, Path chromium,
            Map<ProcessHandle, Ownership> owned) throws Exception {
        Long group = registeredGroup(directory);
        if (hasLiveOwnedProcesses(directory, chromium, owned) || (group != null && !groupMembers(directory, group).isEmpty())) {
            throw new IOException("Test subprocesses remain after worker teardown");
        }
    }

    private static void deleteRunDirectory(Path directory) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                checkDeadline();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                checkDeadline();
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                checkDeadline();
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            private void checkDeadline() throws IOException {
                if (deadline - System.nanoTime() <= 0) {
                    throw new IOException("Test run directory cleanup timed out");
                }
            }
        });
    }

    private static void attempt(List<Exception> failures, Cleanup action) {
        try {
            action.run();
        } catch (Exception error) {
            failures.add(error);
        }
    }

    private record Ownership(Instant started, boolean workspaceOnly) {
        boolean isSameProcess(ProcessHandle.Info info) {
            return started != null && info.startInstant().filter(started::equals).isPresent();
        }
    }

    @FunctionalInterface
    interface Cleanup {
        void run() throws Exception;
    }
}
