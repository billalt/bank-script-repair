package local.bankscriptrepair.ngwi.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.MAC)
@Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WorkerTestTeardownTest {
    private static final String WAIT_FOR_TERM = "print('ready', flush=True)\nwhile True: signal.pause()";

    private static final Path UNUSED_CHROMIUM = Path.of("/usr/bin/false");

    @TempDir
    Path temp;

    @Test
    void failedGroupLookupStillStopsWorkerAndLeavesUnrelatedGroupAlive() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        try (var outsider = startFixture("import os, signal\nos.setsid()\n" + WAIT_FOR_TERM);
                var worker = startFixture("import signal\n" + WAIT_FOR_TERM);
                var socket = WorkerSocket.open()) {
            Files.writeString(directory.resolve("chromium.pgid"), outsider.process().pid() + "\n");
            var error = assertThrows(IOException.class, () -> WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process()));
            assertEquals("Could not verify ownership of the registered test process group", error.getMessage());
            assertTrue(outsider.process().isAlive(), "Teardown signalled the unrelated fixture");
            assertWorkerAndSocketStopped(socket, worker.process());
            assertTrue(Files.isDirectory(directory), "Unverified group record should be retained");
        }
    }

    @Test
    void stopsGroupRegisteredByWorkerDuringTermination() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path evidence = temp.resolve("late-pid");
        Path workspace = Files.createDirectory(directory.resolve("playwright-fixture"));
        String marker = "--user-data-dir=" + workspace.resolve("profile");
        String launcher = """
                import pathlib, signal, subprocess, sys
                def terminate(_signal, _frame):
                    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)", sys.argv[3]],
                        start_new_session=True, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL)
                    record = str(child.pid) + "\\n"
                    pathlib.Path(sys.argv[2]).write_text(record)
                    pathlib.Path(sys.argv[1]).write_text(record)
                    sys.exit(0)
                signal.signal(signal.SIGTERM, terminate)
                print('ready', flush=True)
                while True: signal.pause()
                """;
        try (var worker = startFixture(launcher, directory.resolve("chromium.pgid").toString(), evidence.toString(),
                marker); var socket = WorkerSocket.open()) {
            assertFalse(Files.exists(directory.resolve("chromium.pgid")));
            Path fixtureBrowser = Path.of(worker.process().info().command().orElseThrow());
            Thread.currentThread().interrupt();
            try {
                WorkerTestTeardown.close(directory, fixtureBrowser, socket, worker.process());
                assertTrue(Thread.currentThread().isInterrupted(), "Teardown lost the initial interruption");
            } finally {
                Thread.interrupted();
            }
            assertStopped(directory, socket, worker.process());
            long group = Long.parseLong(Files.readString(evidence).strip());
            assertTrue(WorkerTestTeardown.groupMembers(temp, group).isEmpty(), "Late fixture group remained alive");
        } finally {
            if (Files.exists(evidence)) {
                long group = Long.parseLong(Files.readString(evidence).strip());
                for (ProcessHandle member : WorkerTestTeardown.groupMembers(temp, group)) {
                    if (member.info().arguments().stream().flatMap(Arrays::stream).anyMatch(marker::equals)) {
                        member.destroyForcibly();
                        member.onExit().get(5, TimeUnit.SECONDS);
                    }
                }
            }
        }
    }

    @Test
    void stopsLauncherStartedAfterInitialDiscovery() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path blockedInput = temp.resolve("blocked-input");
        Path evidence = temp.resolve("launcher-pid");
        Path launcher = writeLauncher(directory, "printf 'ready\\n'\nread -r line < \"$1\"\n");
        String workerScript = """
                import os, pathlib, signal, socket, subprocess, sys
                port, script, fifo, evidence = sys.argv[1:]
                os.mkfifo(fifo)
                if os.fork() == 0:
                    with socket.create_connection(("127.0.0.1", int(port)), timeout=5) as control:
                        if control.recv(1) == b"x":
                            child = subprocess.Popen(["/bin/sh", script, fifo], start_new_session=True,
                                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
                            pathlib.Path(evidence).write_text(str(child.pid))
                            control.sendall(child.stdout.read(6))
                            signal.pause()
                    sys.exit(0)
                print('ready', flush=True)
                while True: signal.pause()
                """;

        try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                var worker = startFixture(workerScript, Integer.toString(listener.getLocalPort()),
                        launcher.toString(), blockedInput.toString(), evidence.toString());
                var outsider = startFixture("import signal\n" + WAIT_FOR_TERM, launcher.toString());
                var socket = WorkerSocket.open()) {
            listener.setSoTimeout(5_000);
            try (var control = listener.accept()) {
                control.setSoTimeout(5_000);
                var driver = worker.process().descendants().findFirst().orElseThrow();
                WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process(), () -> {
                    assertTrue(driver.isAlive(), "Driver stopped before the discovery checkpoint");
                    assertFalse(Files.exists(evidence), "Launcher started before the discovery checkpoint");
                    control.getOutputStream().write('x');
                    assertEquals("ready\n", new String(control.getInputStream().readNBytes(6),
                            StandardCharsets.US_ASCII));
                    assertFalse(Files.exists(directory.resolve("chromium.pgid")));
                });

                long group = Long.parseLong(Files.readString(evidence));
                assertTrue(WorkerTestTeardown.groupMembers(temp, group).isEmpty(), "Late launcher remained alive");
                assertFalse(driver.isAlive(), "Fixture driver remained alive");
                assertTrue(outsider.process().isAlive(), "Teardown signalled an unrelated process");
                assertStopped(directory, socket, worker.process());
            }
        } finally {
            if (Files.exists(evidence)) {
                for (ProcessHandle member : WorkerTestTeardown.groupMembers(temp,
                        Long.parseLong(Files.readString(evidence)))) {
                    var info = member.info();
                    if (WorkerTestTeardown.usesWorkspace(info.command().orElse(""),
                            info.arguments().orElseGet(() -> new String[0]), directory, UNUSED_CHROMIUM)) {
                        member.destroyForcibly();
                        member.onExit().get(5, TimeUnit.SECONDS);
                    }
                }
            }
        }
    }

    @Test
    void recognizesTheExactDirectLauncherExecutable() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path launcher = writeLauncher(directory, "fixture");

        assertTrue(WorkerTestTeardown.usesWorkspace(launcher.toString(), new String[0], directory, UNUSED_CHROMIUM));
        Path similar = Files.createFile(launcher.resolveSibling("launch-chromium-other"));
        assertFalse(WorkerTestTeardown.usesWorkspace(similar.toString(), new String[0], directory, UNUSED_CHROMIUM));
        assertFalse(WorkerTestTeardown.usesWorkspace("/bin/sh", new String[0], directory, UNUSED_CHROMIUM));
    }

    @Test
    void stopsAnInterpretedDetachedLauncherBeforeRegistration() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path unrelatedDirectory = Files.createDirectory(temp.toRealPath().resolve("unrelated"));
        String shell = "printf 'ready\\n'\nread -r line\n";
        String detach = "import os, sys\nos.setsid()\nos.execv('/bin/sh', ['/bin/sh', sys.argv[1]])";
        Path launcher = writeLauncher(directory, shell);
        Path unrelatedLauncher = writeLauncher(unrelatedDirectory, shell);

        try (var worker = startFixture("import signal\n" + WAIT_FOR_TERM);
                var owned = startFixture(detach, launcher.toString());
                var outsider = startFixture(detach, unrelatedLauncher.toString());
                var socket = WorkerSocket.open()) {
            ProcessHandle member = owned.process().toHandle();
            assertFalse(worker.process().descendants().anyMatch(member::equals));
            assertFalse(member.info().command().orElseThrow().startsWith(directory.toString()));
            assertEquals(launcher.toString(), member.info().arguments().orElseThrow()[0]);
            assertFalse(Files.exists(directory.resolve("chromium.pgid")));

            WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process());

            assertTrue(owned.process().waitFor(5, TimeUnit.SECONDS), "Unregistered launcher remained alive");
            assertTrue(WorkerTestTeardown.groupMembers(temp, member.pid()).isEmpty());
            assertTrue(outsider.process().isAlive(), "Teardown signalled the unrelated launcher");
            assertStopped(directory, socket, worker.process());
        }
    }

    @Test
    void leavesTheObserverOfTheSameLauncherAlive() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path launcher = writeLauncher(directory, "ready\n");
        try (var worker = startFixture("import signal\n" + WAIT_FOR_TERM);
                var observer = startFixture(List.of("/usr/bin/tail", "-f", launcher.toString()));
                var socket = WorkerSocket.open()) {
            WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process());
            assertTrue(observer.process().isAlive(), "Teardown signalled the unrelated launcher observer");
            assertStopped(directory, socket, worker.process());
        }
    }

    @Test
    void leavesProcessesWithMisleadingArgumentsAlive() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path launcher = writeLauncher(directory, "unused\n");
        Path otherScript = Files.writeString(temp.resolve("other.sh"), "printf 'ready\\n'\nread -r line\n");
        String profile = "--user-data-dir=" + launcher.getParent().resolve("profile");

        try (var worker = startFixture("import signal\n" + WAIT_FOR_TERM);
                var inline = startFixture(List.of("/bin/sh", "-c", "printf 'ready\\n'; read -r line",
                        launcher.toString()));
                var other = startFixture(List.of("/bin/sh", otherScript.toString(), launcher.toString(), profile));
                var socket = WorkerSocket.open()) {
            WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process());
            assertTrue(inline.process().isAlive(), "Teardown accepted a launcher path passed to -c");
            assertTrue(other.process().isAlive(), "Teardown accepted a launcher path after another script operand");
            assertStopped(directory, socket, worker.process());
        }
    }

    private static Path writeLauncher(Path directory, String script) throws IOException {
        Path workspace = Files.createDirectory(directory.resolve("playwright-fixture"));
        return Files.writeString(workspace.resolve("launch-chromium"), script);
    }

    @Test
    void preservesTestFailureWhenCleanupAlsoFails() throws Exception {
        Path directory = Files.createDirectory(temp.toRealPath().resolve("run"));
        Path outside = Files.writeString(temp.resolve("outside-fixture"), "keep");
        Files.createSymbolicLink(directory.resolve("outside-link"), outside);
        var intended = new AssertionError("synthetic primary test failure");

        try (var worker = startFixture("import signal\n" + WAIT_FOR_TERM); var socket = WorkerSocket.open()) {
            Files.writeString(directory.resolve("chromium.pgid"), "invalid\n");
            var failure = assertThrows(AssertionError.class, () -> {
                try (AutoCloseable teardown = () -> WorkerTestTeardown.close(directory, UNUSED_CHROMIUM, socket, worker.process())) {
                    throw intended;
                }
            });
            assertSame(intended, failure);
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("Invalid test process group registration", failure.getSuppressed()[0].getMessage());
            assertWorkerAndSocketStopped(socket, worker.process());
            assertTrue(Files.isDirectory(directory), "Invalid group record should be retained");
            assertEquals("keep", Files.readString(outside));
        }
    }

    private static void assertStopped(Path directory, WorkerSocket socket, Process process) {
        assertWorkerAndSocketStopped(socket, process);
        assertFalse(Files.exists(directory), "Test run directory was not removed");
    }

    private static void assertWorkerAndSocketStopped(WorkerSocket socket, Process process) {
        assertFalse(process.isAlive(), "Fixture worker is still alive");
        assertFalse(Files.exists(socket.endpoint().socketPath().getParent()), "Socket directory was not removed");
    }

    private static FixtureProcess startFixture(String script, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("/usr/bin/python3", "-c", script));
        command.addAll(List.of(arguments));
        return startFixture(command);
    }

    private static FixtureProcess startFixture(List<String> command) throws Exception {
        var fixture = new FixtureProcess(new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start());
        try {
            var ready = new FutureTask<>(() -> new String(fixture.process().getInputStream().readNBytes(6),
                    StandardCharsets.US_ASCII));
            Thread.startVirtualThread(ready);
            assertEquals("ready\n", ready.get(5, TimeUnit.SECONDS));
            return fixture;
        } catch (Exception | AssertionError failure) {
            try (fixture) {
                throw failure;
            }
        }
    }

    private record FixtureProcess(Process process) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            if (process.isAlive()) {
                process.destroyForcibly();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new IOException("Fixture process did not stop");
                }
            }
        }
    }
}
