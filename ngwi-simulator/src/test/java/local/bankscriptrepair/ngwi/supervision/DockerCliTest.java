package local.bankscriptrepair.ngwi.supervision;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
