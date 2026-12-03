package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class RunJournal implements AutoCloseable {
    private static final String SUFFIX = ".run";
    private final Path root;
    private final FileChannel channel;
    private final FileLock lock;
    private final UUID scope;

    RunJournal(Path root) throws IOException {
        this.root = DockerCli.absolute(root);
        var mode = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(root, PosixFilePermissions.asFileAttribute(mode));
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS).equals(mode)) {
            throw new IOException("Run journal requires a private directory");
        }
        channel = FileChannel.open(root.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        try {
            lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Run journal is already in use");
            }
            discardUnpublishedWrites();
            Path identity = root.resolve("scope");
            if (Files.notExists(identity, LinkOption.NOFOLLOW_LINKS)) {
                publish(identity, UUID.randomUUID().toString());
            }
            scope = UUID.fromString(read(identity).strip());
            // Keep Docker client proxy and credential settings out of worker creation.
            publish(root.resolve("config.json"), "{}");
        } catch (IOException | RuntimeException error) {
            channel.close();
            throw new IOException("Could not acquire the run journal", error);
        }
    }

    Entry intent(UUID run, String engine, String image) {
        return new Entry(scope, run, engine, image, null, Phase.CREATING);
    }

    Map<UUID, Entry> readAll() throws IOException {
        var records = new HashMap<UUID, Entry>();
        try (var files = Files.newDirectoryStream(root, "*" + SUFFIX)) {
            for (Path file : files) {
                List<String> fields = read(file).lines().toList();
                if (fields.size() != 6) {
                    throw new IOException("Invalid run journal");
                }
                Entry entry = new Entry(UUID.fromString(fields.get(0)), UUID.fromString(fields.get(1)),
                        fields.get(2), fields.get(3), fields.get(4).equals("-") ? null : fields.get(4),
                        Phase.valueOf(fields.get(5)));
                if (!scope.equals(entry.scope()) || !file.equals(path(entry.run()))) {
                    throw new IOException("Invalid run journal identity");
                }
                records.put(entry.run(), entry);
            }
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid run journal", error);
        }
        return records;
    }

    void write(Entry entry) throws IOException {
        publish(path(entry.run()), String.join("\n", entry.scope().toString(), entry.run().toString(),
                entry.engine(), entry.image(), Objects.toString(entry.containerId(), "-"), entry.phase().name()));
    }

    void remove(UUID run) throws IOException {
        Files.deleteIfExists(path(run));
        syncDirectory();
    }

    private Path path(UUID run) {
        return root.resolve(run + SUFFIX);
    }

    private void discardUnpublishedWrites() throws IOException {
        try (var files = Files.newDirectoryStream(root, "journal-*.part")) {
            for (Path file : files) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(file);
                }
            }
        }
    }

    private static String read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid run journal file");
        }
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var content = ByteBuffer.allocate(1025);
            while (content.hasRemaining() && channel.read(content) != -1) {
                // Read a bounded, small record.
            }
            if (!content.hasRemaining()) {
                throw new IOException("Run journal record exceeds its limit");
            }
            return StandardCharsets.UTF_8.decode(content.flip()).toString();
        }
    }

    private void publish(Path path, String content) throws IOException {
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        Path temporary = Files.createTempFile(root, "journal-", ".part", mode);
        try {
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(content);
                while (bytes.hasRemaining()) {
                    output.write(bytes);
                }
                output.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void syncDirectory() throws IOException {
        try (var directory = FileChannel.open(root, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    @Override
    public void close() throws IOException {
        try (channel; lock) {
            // Release the exclusive journal lease before closing its channel.
        }
    }

    enum Phase { CREATING, IDENTIFIED, REMOVING }

    record Entry(UUID scope, UUID run, String engine, String image, String containerId, Phase phase) {
        Entry {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(run);
            Objects.requireNonNull(phase);
            if (engine == null || !engine.matches("[A-Za-z0-9:_-]{8,128}")
                    || image == null || !image.matches("sha256:[0-9a-f]{64}")
                    || ((phase == Phase.CREATING) != (containerId == null))
                    || (containerId != null && !containerId.matches("[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("Invalid run journal entry");
            }
        }

        String label() {
            return scope + "." + run;
        }

        String name() {
            return "ngwi-" + scope + "-" + run;
        }

        Entry identified(String id) {
            return new Entry(scope, run, engine, image, id, Phase.IDENTIFIED);
        }

        Entry removing() {
            return new Entry(scope, run, engine, image, containerId, Phase.REMOVING);
        }
    }
}
