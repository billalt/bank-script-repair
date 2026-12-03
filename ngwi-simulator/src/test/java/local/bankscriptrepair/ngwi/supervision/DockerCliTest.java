package local.bankscriptrepair.ngwi.supervision;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerCliTest {
    @TempDir Path temporary;

    @Test
    void excludesServerEnvironmentFromDockerClient() throws Exception {
        Path directory = temporary.toRealPath();
        Path executable = Files.writeString(directory.resolve("docker"), """
                #!/bin/sh
                [ -z "${HOME+x}" ] || exit 42
                printf '%s\\n' test-engine
                """);
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        var docker = new DockerCli(executable, directory.resolve("docker.sock"), directory.resolve("seccomp.json"),
                "test-network", directory, RunSupervisor.ResourceLimits.DEFAULT);
        assertEquals("test-engine", docker.identity(Deadline.after(Duration.ofSeconds(3))));
    }

    @Test
    void pumpsAttachedInputWhileWaitingForOutputWithOneCarrier() throws Exception {
        Path directory = temporary.toRealPath();
        Path executable = Files.writeString(directory.resolve("docker"), """
                #!/bin/sh
                IFS= read -r frame || exit 42
                printf '%s\\n' "$frame"
                """);
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var probe = new ProcessBuilder(java.toString(), "-Djdk.virtualThreadScheduler.parallelism=1",
                "-Djdk.virtualThreadScheduler.maxPoolSize=1", "-cp", classpath, PipeExchange.class.getName(),
                directory.toString()).inheritIO().start();
        try {
            assertTrue(probe.waitFor(10, TimeUnit.SECONDS), "Attached exchange did not finish");
            assertEquals(0, probe.exitValue());
        } finally {
            if (probe.isAlive()) {
                probe.destroyForcibly();
            }
        }
    }

    public static final class PipeExchange {
        public static void main(String[] args) throws Exception {
            Path directory = Path.of(args[0]);
            var docker = new DockerCli(directory.resolve("docker"), directory.resolve("docker.sock"),
                    directory.resolve("seccomp.json"), "test-network", directory, RunSupervisor.ResourceLimits.DEFAULT);
            byte[] frame = "test-frame\n".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(frame, docker.exchange("0".repeat(64), frame, Deadline.after(Duration.ofSeconds(3))));
        }
    }
}
