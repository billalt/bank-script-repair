package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import local.bankscriptrepair.ngwi.supervision.RunSupervisor.ResourceLimits;

final class DockerCli implements DockerEngine {
    private static final String LABEL = "local.ngwi.isolation.run";
    private static final int FRAME_LIMIT = 1024 * 1024 + Integer.BYTES;
    private static final Pattern CONTAINER_ID = Pattern.compile("[0-9a-f]{64}");
    private final Path executable;
    private final String endpoint;
    private final Path seccomp;
    private final Path clientConfig;
    private final String network;
    private final ResourceLimits resources;

    DockerCli(Path executable, Path socket, Path seccomp, String network, Path clientConfig,
              ResourceLimits resources) {
        this.executable = absolute(executable);
        this.endpoint = "unix://" + absolute(socket);
        this.seccomp = absolute(seccomp);
        this.clientConfig = absolute(clientConfig);
        if (network == null || !network.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")
                || List.of("host", "none", "default", "bridge").contains(network)) {
            throw new IllegalArgumentException("Expected a dedicated Docker bridge network");
        }
        this.network = network;
        this.resources = resources;
    }

    @Override
    public String identity(Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        String identity = text(deadline, "info", "--format", "{{.ID}}").strip();
        if (!identity.matches("[A-Za-z0-9:_-]{8,128}")) {
            throw new IOException("Docker engine identity unavailable");
        }
        return identity;
    }

    @Override
    public void verifyImage(String image, Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        String limitsFormat = "{{.MemoryLimit}} {{.SwapLimit}} {{.CPUCfsQuota}} {{.PidsLimit}} {{.NCPU}}";
        String[] limits = text(deadline, "info", "--format", limitsFormat).strip().split(" ", -1);
        if (limits.length != 5 || !"true".equals(limits[0]) || !"true".equals(limits[1])
                || !"true".equals(limits[2]) || !"true".equals(limits[3]) || !limits[4].matches("[1-9][0-9]*")
                || resources.cpus().compareTo(new BigDecimal(limits[4])) > 0) {
            throw new IOException("Docker cannot enforce the configured worker limits");
        }
        String format = "{{.Id}} {{.Os}}/{{.Architecture}}";
        if (!text(deadline, "image", "inspect", "--format", format, image).strip().equals(image + " linux/arm64")) {
            throw new IOException("Pinned worker image is unavailable for linux/arm64");
        }
        if (!"bridge".equals(text(deadline, "network", "inspect", "--format", "{{.Driver}}", network).strip())) {
            throw new IOException("Worker network is not a Docker bridge");
        }
    }

    @Override
    public String create(RunJournal.Entry entry, Path bundle, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException {
        String mount = "type=bind,src=" + absolute(bundle) + ",dst=/bundle,readonly";
        String memory = resources.memoryMiB() + "m";
        String id = text(deadline, "container", "create", "--name", entry.name(),
                "--label", LABEL + "=" + entry.label(), "--platform", "linux/arm64", "--pull", "never",
                "--interactive", "--user", "1001:1001", "--init", "--ipc", "private",
                "--memory", memory, "--memory-swap", memory, "--cpus", resources.cpus().toPlainString(),
                "--pids-limit", Integer.toString(resources.pids()), "--shm-size", resources.sharedMemoryMiB() + "m",
                "--network", network, "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "--security-opt", "seccomp=" + seccomp, "--log-driver", "none", "--restart", "no",
                "--no-healthcheck", "--read-only", "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=768m,mode=1777",
                "--mount", mount, entry.image()).strip();
        requireId(id);
        return id;
    }

    @Override
    public Optional<Container> find(RunJournal.Entry entry, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException {
        String label = "label=" + LABEL + "=" + entry.label();
        var matches = text(deadline, "container", "ls", "--all", "--quiet", "--no-trunc", "--filter", label)
                .lines().filter(line -> !line.isBlank()).toList();
        if (matches.isEmpty()) {
            // A Docker ID or name under different labels is an identity conflict, not absence.
            if (listed("name=^/" + entry.name() + "$", deadline)
                    || (entry.containerId() != null && listed("id=" + entry.containerId(), deadline))) {
                throw new IOException("Container ownership is uncertain");
            }
            return Optional.empty();
        }
        if (matches.size() != 1) {
            throw new IOException("Container ownership is ambiguous");
        }
        String id = matches.getFirst();
        requireId(id);
        String format = "{{.Id}} {{.Name}} {{.Image}} {{index .Config.Labels \"" + LABEL
                + "\"}} {{.State.Status}} {{.State.OOMKilled}}";
        String[] fields = text(deadline, "container", "inspect", "--format", format, id).strip().split(" ", -1);
        if (fields.length != 6 || !id.equals(fields[0]) || !("/" + entry.name()).equals(fields[1])
                || !entry.image().equals(fields[2]) || !entry.label().equals(fields[3])
                || (entry.containerId() != null && !entry.containerId().equals(id))
                || (!"true".equals(fields[5]) && !"false".equals(fields[5]))) {
            throw new IOException("Container ownership verification failed");
        }
        return Optional.of(new Container(id, fields[4], Boolean.parseBoolean(fields[5])));
    }

    private boolean listed(String filter, Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        return !text(deadline, "container", "ls", "--all", "--quiet", "--no-trunc", "--filter", filter).isBlank();
    }

    @Override
    public byte[] exchange(String id, byte[] frame, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException {
        requireId(id);
        return execute(deadline, FRAME_LIMIT, frame, "container", "start", "--attach", "--interactive", id);
    }

    @Override
    public void stop(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        requireId(id);
        text(deadline.capped(Duration.ofSeconds(3)), "container", "stop", "--time", "1", id);
    }

    @Override
    public void kill(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        requireId(id);
        text(deadline, "container", "kill", "--signal", "KILL", id);
    }

    @Override
    public void remove(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException {
        requireId(id);
        text(deadline, "container", "rm", "--volumes", id);
    }

    private String text(Deadline deadline, String... arguments) throws IOException, InterruptedException, TimeoutException {
        return new String(execute(deadline, 8192, null, arguments), StandardCharsets.UTF_8);
    }

    private byte[] execute(Deadline deadline, int limit, byte[] input, String... arguments)
            throws IOException, InterruptedException, TimeoutException {
        deadline.remaining();
        var command = new ArrayList<>(List.of(executable.toString(), "--config", clientConfig.toString(), "--host", endpoint));
        command.addAll(Arrays.asList(arguments));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        // The endpoint and client config are explicit. Keep server-side secrets out of the CLI environment.
        builder.environment().clear();
        var process = builder.start();
        var reader = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                byte[] data = stream.readNBytes(limit + 1);
                if (data.length > limit) {
                    process.destroyForcibly();
                    throw new IOException("Docker response limit exceeded");
                }
                return data;
            }
        });
        var writer = new FutureTask<Void>(() -> {
            try (var stream = process.getOutputStream()) {
                if (input != null) {
                    stream.write(input);
                }
            }
            return null;
        });
        // Java 21 process-pipe reads can pin a virtual-thread carrier while waiting for stdin.
        Thread.ofPlatform().daemon().name("ngwi-docker-stdout").start(reader);
        Thread.ofPlatform().daemon().name("ngwi-docker-stdin").start(writer);
        try {
            if (!process.waitFor(deadline.remaining(), TimeUnit.NANOSECONDS)) {
                throw new TimeoutException();
            }
            if (process.exitValue() != 0) {
                throw new IOException("Docker operation failed");
            }
            writer.get(deadline.remaining(), TimeUnit.NANOSECONDS);
            return reader.get(deadline.remaining(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException error) {
            throw new IOException("Docker stream failed");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            writer.cancel(true);
            reader.cancel(true);
        }
    }

    static Path absolute(Path path) {
        if (path == null || !path.isAbsolute() || !path.normalize().equals(path)
                || path.toString().codePoints().anyMatch(ch -> Character.isISOControl(ch) || ch == ',' || ch == '"')) {
            throw new IllegalArgumentException("Expected a safe absolute Docker path");
        }
        return path;
    }

    private static void requireId(String id) throws IOException {
        if (!CONTAINER_ID.matcher(id).matches()) {
            throw new IOException("Invalid full Docker container ID");
        }
    }
}
