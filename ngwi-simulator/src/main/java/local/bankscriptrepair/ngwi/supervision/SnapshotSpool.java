package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Exclusively owned, private directory. The caller serializes file mutations. */
final class SnapshotSpool implements AutoCloseable {
    static final int MAX_PAYLOAD = 512 * 1024;
    static final int MAX_FILES = 4096;
    private static final String PENDING = ".json";
    private static final String REJECTED = ".rejected";
    private static final String FILE_NAME = "[a-f0-9-]{36}-(?:[0-9]|1[0-5])\\.(?:json|rejected)";
    private static final String PART_NAME = "snapshot-[0-9]+\\.part";
    private static final Set<PosixFilePermission> DIRECTORY_MODE =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_MODE =
            PosixFilePermissions.fromString("rw-------");
    private static final Set<Path> OPEN_DIRECTORIES = ConcurrentHashMap.newKeySet();
    private final Path root;
    private final String prefix;
    private final UserPrincipal owner;
    private final FileChannel lockChannel;
    private final FileLock lock;

    SnapshotSpool(Path directory) throws IOException {
        this(directory, "");
    }

    SnapshotSpool(Path directory, String prefix) throws IOException {
        this.prefix = prefix;
        Path path = directory.toAbsolutePath().normalize();
        var newParents = new ArrayList<Path>();
        for (Path current = path; !Files.exists(current, NOFOLLOW_LINKS); current = current.getParent()) {
            newParents.add(current.getParent());
        }
        Files.createDirectories(path, PosixFilePermissions.asFileAttribute(DIRECTORY_MODE));
        var attrs = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        owner = path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!attrs.isDirectory() || !attrs.permissions().equals(DIRECTORY_MODE) || !attrs.owner().equals(owner)) {
            throw new IOException("Snapshot spool requires an owned private directory");
        }
        root = path.toRealPath();
        // Some POSIX file locks are released when any descriptor for the inode closes in this process.
        if (!OPEN_DIRECTORIES.add(root)) throw new IOException("Snapshot spool already in use");
        try {
            Path lockPath = root.resolve("lock");
            if (Files.exists(lockPath, NOFOLLOW_LINKS)) safeFile(lockPath);
            lockChannel = FileChannel.open(lockPath, Set.of(CREATE, WRITE, NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(FILE_MODE));
            try {
                safeFile(lockPath);
                lock = lockChannel.tryLock();
                if (lock == null) throw new IOException("Snapshot spool already in use");
                for (Path parent : newParents) syncDirectory(parent.toRealPath());
            } catch (IOException | RuntimeException error) {
                lockChannel.close();
                throw error;
            }
        } catch (IOException | OverlappingFileLockException error) {
            OPEN_DIRECTORIES.remove(root);
            throw new IOException("Could not open and sync the snapshot spool");
        } catch (RuntimeException error) {
            OPEN_DIRECTORIES.remove(root);
            throw error;
        }
    }

    List<FileEntry> recover() throws IOException {
        var entries = new ArrayList<FileEntry>();
        try (var paths = Files.newDirectoryStream(root)) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                if (name.equals("lock")) continue;
                var attrs = safeFile(path);
                if (name.matches(PART_NAME)) {
                    Files.delete(path);
                    continue;
                }
                if (!name.startsWith(prefix) || !name.substring(prefix.length()).matches(FILE_NAME) || entries.size() >= MAX_FILES || attrs.size() > MAX_PAYLOAD) {
                    throw new IOException("Unexpected entry in snapshot spool");
                }
                int suffix = name.lastIndexOf('.');
                entries.add(new FileEntry(name.substring(prefix.length(), suffix), attrs.size(), attrs.lastModifiedTime().toInstant(),
                        name.endsWith(REJECTED)));
            }
        }
        sync();
        return entries;
    }

    FileEntry publish(String id, byte[] payload) throws IOException {
        Path destination = root.resolve(prefix + id + PENDING);
        if (Files.exists(destination, NOFOLLOW_LINKS) || Files.exists(root.resolve(prefix + id + REJECTED), NOFOLLOW_LINKS)) {
            throw new IOException("Duplicate snapshot spool entry");
        }
        Path temporary = Files.createTempFile(root, "snapshot-", ".part", PosixFilePermissions.asFileAttribute(FILE_MODE));
        try {
            try (var output = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                var bytes = ByteBuffer.wrap(payload);
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            Files.move(temporary, destination, ATOMIC_MOVE);
            sync();
            return new FileEntry(id, payload.length, safeFile(destination).lastModifiedTime().toInstant(), false);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    byte[] read(FileEntry entry) throws IOException {
        Path path = path(entry);
        safeFile(path);
        try (var channel = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            return Channels.newInputStream(channel).readNBytes(MAX_PAYLOAD + 1);
        }
    }

    FileEntry reject(FileEntry entry) throws IOException {
        Path destination = root.resolve(prefix + entry.id() + REJECTED);
        if (Files.exists(destination, NOFOLLOW_LINKS)) throw new IOException("Duplicate rejected snapshot");
        Files.move(path(entry), destination, ATOMIC_MOVE);
        sync();
        return new FileEntry(entry.id(), entry.size(), entry.publishedAt(), true);
    }

    void remove(FileEntry entry) throws IOException {
        Files.delete(path(entry));
        sync();
    }

    private Path path(FileEntry entry) {
        return root.resolve(prefix + entry.id() + (entry.rejected() ? REJECTED : PENDING));
    }

    private PosixFileAttributes safeFile(Path path) throws IOException {
        var attrs = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || !attrs.owner().equals(owner) || !attrs.permissions().equals(FILE_MODE)
                || !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS))) {
            throw new IOException("Unsafe snapshot spool file");
        }
        return attrs;
    }

    private void sync() throws IOException {
        syncDirectory(root);
    }

    private static void syncDirectory(Path path) throws IOException {
        try (var directory = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            directory.force(true);
        }
    }

    @Override public synchronized void close() throws IOException {
        if (!lockChannel.isOpen()) return;
        try (lockChannel) {
            lock.release();
        } finally {
            OPEN_DIRECTORIES.remove(root);
        }
    }

    record FileEntry(String id, long size, Instant publishedAt, boolean rejected) {}
}
