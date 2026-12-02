package local.bankscriptrepair.ngwi.worker.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

import local.bankscriptrepair.ngwi.worker.artifact.ArtifactVerificationException.Code;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/** Verifies a pinned bundle and stages the exact verified bytes in a private directory. */
public final class ArtifactVerifier {
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final long MAX_JAR_BYTES = 256L * 1024 * 1024;
    private static final long MAX_BUNDLE_BYTES = 384L * 1024 * 1024;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final String CLASS_PATH_HEADER = "Class-Path:";
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MANIFEST_LINE = Pattern.compile("([0-9a-f]{64})  (.+)");
    private static final Pattern PATH_SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final HexFormat HEX = HexFormat.of();

    private final long maxJarBytes;
    private final long maxBundleBytes;

    public ArtifactVerifier() {
        this(MAX_JAR_BYTES, MAX_BUNDLE_BYTES);
    }

    ArtifactVerifier(long maxJarBytes, long maxBundleBytes) {
        if (maxJarBytes <= 0 || maxBundleBytes < maxJarBytes) {
            throw new IllegalArgumentException("Invalid artifact byte limits");
        }
        this.maxJarBytes = maxJarBytes;
        this.maxBundleBytes = maxBundleBytes;
    }

    /** The caller owns the staging parent and must keep it separate from the published bundle. */
    public VerifiedBundle verify(Path bundleRoot, String expectedDigest, Path stagingParent)
            throws ArtifactVerificationException {
        if (expectedDigest == null || !DIGEST.matcher(expectedDigest).matches()) {
            throw failure(Code.INVALID_EXPECTED_DIGEST);
        }
        Path staging = null;
        try {
            Path root = bundleDirectory(bundleRoot);
            Path parent = bundleDirectory(stagingParent);
            if (parent.startsWith(root)) {
                throw failure(Code.INVALID_BUNDLE_PATH);
            }
            var entries = readManifest(root.resolve("bundle.sha256"), expectedDigest);
            checkInventory(root, entries);
            staging = Files.createTempDirectory(parent, "verified-", PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            var classpath = new ArrayList<Path>(entries.size());
            long bundleBytesLeft = maxBundleBytes;
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            for (var entry : entries.entrySet()) {
                Path copy = staging.resolve(entry.getKey());
                long jarLimit = Math.min(maxJarBytes, bundleBytesLeft);
                bundleBytesLeft -= copyVerifiedJar(root, entry.getKey(), entry.getValue(), copy, jarLimit, buffer);
                classpath.add(copy);
            }
            return new VerifiedBundle(staging, classpath);
        } catch (IOException error) {
            // Recreate coded failures here so raw IO errors and suppressed close errors cannot escape.
            var safe = failure(error instanceof ArtifactVerificationException verification
                    ? verification.code() : Code.IO_ERROR);
            if (staging != null) {
                try {
                    VerifiedBundle.deleteStagingDirectory(staging);
                } catch (IOException cleanup) {
                    safe.addSuppressed(failure(Code.CLEANUP_FAILED));
                }
            }
            throw safe;
        }
    }

    private static Path bundleDirectory(Path directory) throws IOException {
        if (directory == null) {
            throw failure(Code.INVALID_BUNDLE_PATH);
        }
        Path absolute = directory.toAbsolutePath();
        if (!Files.isDirectory(absolute, NOFOLLOW_LINKS) || !absolute.equals(absolute.toRealPath())) {
            throw failure(Code.INVALID_BUNDLE_PATH);
        }
        return absolute;
    }

    private static Map<Path, String> readManifest(Path manifest, String expectedDigest) throws IOException {
        requireRegularFile(manifest, Code.MISSING_MANIFEST);
        byte[] bytes;
        try (var input = Files.newInputStream(manifest, NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_MANIFEST_BYTES + 1);
        }
        if (bytes.length > MAX_MANIFEST_BYTES) {
            throw failure(Code.MANIFEST_TOO_LARGE);
        }
        if (!HEX.formatHex(sha256().digest(bytes)).equals(expectedDigest)) {
            throw failure(Code.MANIFEST_DIGEST_MISMATCH);
        }

        String text;
        try {
            text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw failure(Code.INVALID_MANIFEST);
        }
        if (text.isEmpty() || !text.endsWith("\n")) {
            throw failure(Code.INVALID_MANIFEST);
        }
        String[] lines = text.split("\n", -1);
        Map<Path, String> entries = new LinkedHashMap<>();
        for (int i = 0; i < lines.length - 1; i++) {
            var line = MANIFEST_LINE.matcher(lines[i]);
            if (!line.matches()) {
                throw failure(Code.INVALID_MANIFEST);
            }
            Path path = jarPath(line.group(2));
            if (entries.putIfAbsent(path, line.group(1)) != null) {
                throw failure(Code.DUPLICATE_JAR);
            }
        }
        return entries;
    }

    private static Path jarPath(String name) throws ArtifactVerificationException {
        if (name.length() > 1024 || !isJar(name)) {
            throw failure(Code.INVALID_BUNDLE_PATH);
        }
        for (String segment : name.split("/", -1)) {
            if (!PATH_SEGMENT.matcher(segment).matches()) {
                throw failure(Code.INVALID_BUNDLE_PATH);
            }
        }
        return Path.of(name);
    }

    private static void checkInventory(Path root, Map<Path, String> entries) throws IOException {
        var found = new HashSet<Path>();
        var fileKeys = new HashSet<Object>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink()) {
                    throw failure(Code.INVALID_BUNDLE_PATH);
                }
                if (isJar(file.getFileName().toString())) {
                    Path relative = root.relativize(file);
                    if (!entries.containsKey(relative)) {
                        throw failure(Code.UNLISTED_JAR);
                    }
                    if (!attributes.isRegularFile()) {
                        throw failure(Code.INVALID_BUNDLE_PATH);
                    }
                    Object key = attributes.fileKey();
                    if (key != null && !fileKeys.add(key)) {
                        throw failure(Code.DUPLICATE_JAR);
                    }
                    found.add(relative);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (found.size() != entries.size()) {
            throw failure(Code.MISSING_JAR);
        }
    }

    private static long copyVerifiedJar(Path root, Path relative, String expectedDigest, Path copy,
            long byteLimit, byte[] buffer) throws IOException {
        Path source = root.resolve(relative);
        requireRegularFile(source, Code.MISSING_JAR);
        if (!source.equals(source.toRealPath())) {
            throw failure(Code.INVALID_BUNDLE_PATH);
        }
        Files.createDirectories(copy.getParent());
        MessageDigest digest = sha256();
        long copied = 0;
        try (var input = new DigestInputStream(Files.newInputStream(source, NOFOLLOW_LINKS), digest);
             var output = Files.newOutputStream(copy, CREATE_NEW, WRITE)) {
            while (true) {
                long bytesLeft = byteLimit - copied;
                // Read at most one byte past the limit to distinguish an exact fit from overflow.
                int readLength = (int) Math.min(bytesLeft, buffer.length - 1) + 1;
                int count = input.read(buffer, 0, readLength);
                if (count == -1) {
                    break;
                }
                if (count > bytesLeft) {
                    throw failure(Code.ARTIFACT_TOO_LARGE);
                }
                output.write(buffer, 0, count);
                copied += count;
            }
        }
        if (!HEX.formatHex(digest.digest()).equals(expectedDigest)) {
            throw failure(Code.JAR_DIGEST_MISMATCH);
        }
        checkJarManifest(copy);
        Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("r--------"));
        return copied;
    }

    private static void checkJarManifest(Path copy) throws ArtifactVerificationException {
        try (var jar = new JarFile(copy.toFile(), false)) {
            var manifests = jar.stream().filter(entry -> JarFile.MANIFEST_NAME.equalsIgnoreCase(entry.getName()))
                    .limit(2).toList();
            if (manifests.isEmpty()) {
                return;
            }
            if (manifests.size() != 1 || manifests.getFirst().isDirectory()) {
                throw failure(Code.INVALID_JAR);
            }
            try (var input = jar.getInputStream(manifests.getFirst())) {
                byte[] bytes = input.readNBytes(MAX_MANIFEST_BYTES + 1);
                if (bytes.length > MAX_MANIFEST_BYTES) {
                    throw failure(Code.INVALID_JAR);
                }
                // A JAR header starts at column zero. Folded lines start with a space.
                // Reading just the header avoids the JDK manifest parser logging raw attribute names.
                if (new String(bytes, ISO_8859_1).lines().anyMatch(line ->
                        line.regionMatches(true, 0, CLASS_PATH_HEADER, 0, CLASS_PATH_HEADER.length()))) {
                    throw failure(Code.JAR_CLASS_PATH_NOT_ALLOWED);
                }
            }
        } catch (ArtifactVerificationException error) {
            throw error;
        } catch (IOException error) {
            throw failure(Code.INVALID_JAR);
        }
    }

    private static void requireRegularFile(Path file, Code missing) throws IOException {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS).isRegularFile()) {
                throw failure(Code.INVALID_BUNDLE_PATH);
            }
        } catch (NoSuchFileException error) {
            throw failure(missing);
        }
    }

    private static boolean isJar(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static ArtifactVerificationException failure(Code code) {
        return new ArtifactVerificationException(code);
    }
}
