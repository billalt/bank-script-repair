package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.ngwi.NgwiSimulatorApplication;
import local.bankscriptrepair.ngwi.execution.ExecutionJson;
import local.bankscriptrepair.ngwi.execution.RunRequest;
import local.bankscriptrepair.ngwi.execution.RunStatus;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;

import static local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode.WORKER_RESOURCE_EXHAUSTED;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "NGWI_DOCKER_IT_IMAGE", matches = "sha256:[0-9a-f]{64}")
class SupervisorDockerIT {
    @TempDir Path temporary;
    private RunSupervisor.Configuration settings;
    private BankScriptRegistry registry;

    @BeforeEach void setup() throws Exception {
        Path bundle = Path.of(required("NGWI_DOCKER_IT_BUNDLE")).toRealPath();
        registry = registryFor(bundle, "local.bankscriptrepair.mockbank.v1.MockBankV1Script");
        settings = new RunSupervisor.Configuration(Path.of(required("NGWI_DOCKER_IT_CLI")),
                Path.of(required("NGWI_DOCKER_IT_SOCKET")), Path.of(required("NGWI_DOCKER_IT_SECCOMP")),
                required("NGWI_DOCKER_IT_NETWORK"), required("NGWI_DOCKER_IT_IMAGE"), temporary.resolve("journal"),
                Duration.ofSeconds(35), Duration.ofSeconds(8));
    }

    @Test void servesCatalogAndExecutesViaRestUsingConfiguredDocker() throws Exception {
        try (var app = new SpringApplicationBuilder(NgwiSimulatorApplication.class).properties(Map.ofEntries(
                Map.entry("ngwi.catalog-path", temporary.resolve("catalog.json").toString()),
                Map.entry("ngwi.artifact-root", Path.of(required("NGWI_DOCKER_IT_BUNDLE")).toRealPath().getParent().toString()),
                Map.entry("ngwi.runtime.docker-executable", settings.dockerExecutable().toString()),
                Map.entry("ngwi.runtime.docker-socket", settings.dockerSocket().toString()),
                Map.entry("ngwi.runtime.seccomp-profile", settings.seccompProfile().toString()),
                Map.entry("ngwi.runtime.network", settings.network()),
                Map.entry("ngwi.runtime.image-id", settings.imageId()),
                Map.entry("ngwi.runtime.journal-directory", settings.journalDirectory().toString()),
                Map.entry("ngwi.banks.mock-bank.base-uri", required("NGWI_DOCKER_IT_BANK_URL")),
                Map.entry("ngwi.banks.mock-bank.username", "demo_user"),
                Map.entry("ngwi.banks.mock-bank.password", "demo_password"),
                Map.entry("ngwi.banks.mock-bank.launch-timeout", "15s"),
                Map.entry("ngwi.banks.mock-bank.navigation-timeout", "15s"),
                Map.entry("ngwi.banks.mock-bank.selector-timeout", "5s"))).run("--server.port=0");
             var client = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var base = URI.create("http://127.0.0.1:" + port + "/api/v1/");
            var scripts = client.send(HttpRequest.newBuilder(base.resolve("scripts")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, scripts.statusCode(), scripts::body);
            assertTrue(scripts.body().contains("\"scriptVersion\":\"v1\""));

            var response = client.send(HttpRequest.newBuilder(base.resolve("runs"))
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(45))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"bankId\":\"mock-bank\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response::body);
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var outcome = ExecutionJson.decodeOutcome(response.body());
            assertEquals(RunStatus.SUCCESS, outcome.status());
            assertEquals(2, outcome.snapshot().accounts().size());
            String scope = Files.readString(settings.journalDirectory().resolve("scope")).strip();
            assertTrue(scopeContainers(scope).isEmpty());
        }
    }

    private BankScriptRegistry registryFor(Path bundle, String implementationClass) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(bundle.resolve("bundle.sha256"))));
        Path catalog = Files.writeString(temporary.resolve("catalog.json"), """
                {"banks":[{"bankId":"mock-bank","defaultVersion":"v1","scripts":[{
                "scriptVersion":"v1","implementationClass":"%s",
                "artifactRevision":"integration","bundleLocation":"%s","artifactDigest":"%s"}]}]}
                """.formatted(implementationClass, bundle.getFileName(), digest));
        return new BankScriptRegistry(catalog, bundle.getParent());
    }

    @Test void concurrentSandboxedWorkersReturnSnapshotsAndRemoveTheirContainers() throws Exception {
        var config = new BankScriptConfig(URI.create(required("NGWI_DOCKER_IT_BANK_URL")), "demo_user",
                "demo_password", Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(5));
        try (var supervisor = new RunSupervisor(registry, settings)) {
            var first = runAsync(() -> supervisor.run(new RunRequest("mock-bank", null), config).orElseThrow());
            var second = runAsync(() -> supervisor.run(new RunRequest("mock-bank", "v1"), config).orElseThrow());
            String scope = Files.readString(settings.journalDirectory().resolve("scope")).strip();
            List<String> containers = await(() -> {
                var observed = scopeContainers(scope);
                return observed.size() == 2 ? observed : null;
            });
            assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                    assertTrue(supervisor.run(new RunRequest("mock-bank", null), config).isEmpty()));
            for (String id : containers) {
                String inspect = command("container", "inspect", id);
                assertFalse(inspect.contains(config.password()));
                assertFalse(inspect.contains(config.username()));
                assertEquals("1001:1001 private none false", command("container", "inspect", "--format",
                        "{{.Config.User}} {{.HostConfig.IpcMode}} {{.HostConfig.LogConfig.Type}} {{.HostConfig.Privileged}}", id));
                assertEquals("1610612736 1610612736 2000000000 256 134217728",
                        command("container", "inspect", "--format", "{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} "
                                + "{{.HostConfig.NanoCpus}} {{.HostConfig.PidsLimit}} {{.HostConfig.ShmSize}}", id));
                await(() -> sandboxed(id) ? Boolean.TRUE : null);
            }
            var a = first.get(35, TimeUnit.SECONDS);
            var b = second.get(35, TimeUnit.SECONDS);
            for (var outcome : List.of(a, b)) {
                assertEquals(RunStatus.SUCCESS, outcome.status(), () -> outcome.toString());
                assertEquals(2, outcome.snapshot().accounts().size());
                assertEquals(10, outcome.snapshot().accounts().stream().mapToInt(account -> account.transactions().size()).sum());
            }
            assertNotEquals(a.runId(), b.runId());
            assertTrue(scopeContainers(scope).isEmpty());
        }
    }

    @Test void dockerOomReturnsResourceFailureAndRemovesTheContainer() throws Exception {
        Path bundle = Files.createDirectory(temporary.resolve("oom-bundle"));
        String implementation = MemoryExhaustionScript.class.getName();
        String classFile = implementation.replace('.', '/') + ".class";
        Path jar = bundle.resolve("pressure.jar");
        try (var archive = new JarOutputStream(Files.newOutputStream(jar));
             var contents = MemoryExhaustionScript.class.getResourceAsStream("/" + classFile)) {
            archive.putNextEntry(new JarEntry(classFile));
            contents.transferTo(archive);
            archive.closeEntry();
        }
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        Files.writeString(bundle.resolve("bundle.sha256"), digest + "  pressure.jar\n");
        var config = new BankScriptConfig(URI.create("https://example.test"), "synthetic-user", "synthetic-password",
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1));
        var limited = new RunSupervisor.Configuration(settings.dockerExecutable(), settings.dockerSocket(),
                settings.seccompProfile(), settings.network(), settings.imageId(), settings.journalDirectory(),
                1, settings.executionTimeout(), settings.cleanupTimeout(),
                new RunSupervisor.ResourceLimits(192, new BigDecimal("1.5"), 96, 32));
        try (var supervisor = new RunSupervisor(registryFor(bundle, implementation), limited)) {
            var result = supervisor.run(new RunRequest("mock-bank", null), config).orElseThrow();
            assertEquals(WORKER_RESOURCE_EXHAUSTED, result.infrastructureFailure(), result::toString);
            assertNull(result.snapshot());
            String scope = Files.readString(limited.journalDirectory().resolve("scope")).strip();
            assertTrue(scopeContainers(scope).isEmpty());
        }
    }

    @Test void recoveryRemovesDetachedTermResistantDescendantsAndPreservesUnrelatedContainer() throws Exception {
        Path evidence = Files.createDirectory(temporary.resolve("evidence"));
        Files.setPosixFilePermissions(evidence, PosixFilePermissions.fromString("rwxrwxrwx"));
        String unrelated = command("container", "run", "-d", "--init", "--network", "none", "--ipc", "private",
                "--user", "1001:1001", "--cap-drop", "ALL", "--entrypoint", "/bin/sleep", settings.imageId(), "45");
        String target = null;
        String volume = null;
        try {
            try (var journal = new RunJournal(settings.journalDirectory())) {
                var intent = journal.intent(UUID.randomUUID(), command("info", "--format", "{{.ID}}"), settings.imageId());
                journal.write(intent);
                target = command("container", "create", "--name", intent.name(), "--label",
                        "local.ngwi.isolation.run=" + intent.label(), "--init", "--ipc", "private", "--network", "none",
                        "--user", "1001:1001", "--cap-drop", "ALL", "--entrypoint", "/bin/sh", "--mount",
                        "type=bind,src=" + evidence.toRealPath() + ",dst=/evidence",
                        "--volume", "/anonymous-test", settings.imageId(), "-c", """
                        trap '' TERM
                        setsid sh -c 'trap "" TERM; echo "$$" > /evidence/pid;
                            while :; do echo alive >> /evidence/heartbeat; sleep 0.1; done' &
                        wait
                        """);
                volume = command("container", "inspect", "--format",
                        "{{range .Mounts}}{{if eq .Destination \"/anonymous-test\"}}{{.Name}}{{end}}{{end}}", target);
                assertTrue(volume.matches("[0-9a-f]{64}"));
                journal.write(intent.identified(target));
                command("container", "start", target);
            }
            String pid = await(() -> Files.exists(evidence.resolve("heartbeat"))
                    ? Files.readString(evidence.resolve("pid")).strip() : null);
            String dimensions = command("exec", target, "ps", "-o", "pid=,pgid=,sid=", "-p", pid);
            assertEquals(List.of(pid, pid, pid), List.of(dimensions.split("\\s+")));
            assertNotEquals(command("exec", target, "readlink", "/proc/1/ns/pid"),
                    command("exec", unrelated, "readlink", "/proc/1/ns/pid"));
            assertNotEquals(command("exec", target, "readlink", "/proc/1/ns/ipc"),
                    command("exec", unrelated, "readlink", "/proc/1/ns/ipc"));
            try (var ignored = new RunSupervisor(registry, settings)) {
                assertFalse(command("container", "ls", "-aq", "--no-trunc").lines().toList().contains(target));
                assertFalse(command("volume", "ls", "-q").lines().toList().contains(volume));
                long stopped = Files.size(evidence.resolve("heartbeat"));
                Thread.sleep(300);
                assertEquals(stopped, Files.size(evidence.resolve("heartbeat")));
                assertEquals("running", command("container", "inspect", "--format", "{{.State.Status}}", unrelated));
            }
        } finally {
            if (target != null) {
                unchecked("container", "rm", "--force", "--volumes", target);
            }
            if (volume != null && volume.matches("[0-9a-f]{64}")) {
                unchecked("volume", "rm", volume);
            }
            unchecked("container", "rm", "--force", unrelated);
        }
    }

    private List<String> scopeContainers(String scope) throws Exception {
        return command("container", "ls", "-aq", "--no-trunc", "--filter",
                "name=^/ngwi-" + scope + "-").lines().filter(line -> !line.isBlank()).toList();
    }

    private boolean sandboxed(String id) throws Exception {
        var sample = unchecked("exec", id, "sh", "-c", """
                test "$(id -u)" = 1001 || exit 2
                if chroot / /bin/true 2>/dev/null; then exit 2; fi
                baseline=$(awk '$1 == "Seccomp_filters:" {print $2}' /proc/self/status)
                test -n "$baseline" || exit 2
                for p in /proc/[0-9]*; do
                    cmd=$(tr '\\000' ' ' < "$p/cmdline" 2>/dev/null) || continue
                    case "$cmd" in
                        /ms-playwright/*chrome-headless-shell*--type=renderer*)
                            grep -Eq '^Uid:[[:space:]]+1001[[:space:]]' "$p/status" &&
                            grep -Eq '^NoNewPrivs:[[:space:]]+1$' "$p/status" &&
                            grep -Eq '^Seccomp:[[:space:]]+2$' "$p/status" &&
                            grep -Eq '^CapEff:[[:space:]]+0+$' "$p/status" &&
                            filters=$(awk '$1 == "Seccomp_filters:" {print $2}' "$p/status") &&
                            test "$filters" -gt "$baseline" && exit 0;;
                    esac
                done
                exit 1
                """);
        return sample.exit() == 0;
    }

    private String command(String... arguments) throws Exception {
        var result = unchecked(arguments);
        assertEquals(0, result.exit(), "Docker test command failed: " + arguments[0]);
        return result.output();
    }

    private CommandResult unchecked(String... arguments) throws Exception {
        var args = new ArrayList<>(List.of(settings.dockerExecutable().toString(), "--host", "unix://" + settings.dockerSocket()));
        args.addAll(List.of(arguments));
        var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("DOCKER_CONTEXT");
        var process = builder.start();
        try {
            var output = runAsync(() -> new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            return new CommandResult(process.exitValue(), output.get(2, TimeUnit.SECONDS).strip());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required");
        return value;
    }

    private static <T> FutureTask<T> runAsync(Callable<T> operation) {
        var task = new FutureTask<>(operation);
        Thread.startVirtualThread(task);
        return task;
    }

    private static <T> T await(Callable<T> operation) throws Exception {
        long limit = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (System.nanoTime() < limit) {
            T value = operation.call();
            if (value != null) return value;
            Thread.sleep(50);
        }
        return fail("Docker acceptance observation expired");
    }

    private record CommandResult(int exit, String output) {}
}
