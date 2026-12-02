package local.bankscriptrepair.ngwi.worker.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import local.bankscriptrepair.ngwi.worker.artifact.ArtifactVerificationException.Code;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArtifactVerifierTest {
    private static final String DIGEST = "a".repeat(64);
    private final ArtifactVerifier verifier = new ArtifactVerifier();

    @TempDir
    Path temp;

    private Path bundle;
    private Path staging;

    @BeforeEach
    void setUp() throws IOException {
        Path root = temp.toRealPath();
        bundle = Files.createDirectory(root.resolve("bundle"));
        staging = Files.createDirectory(root.resolve("staging"));
    }

    @Test
    void stagesExactBytesInClasspathOrderAndCleansUpOnClose() throws Exception {
        Path script = jar("z-script.jar");
        Path dependency = jar("lib/a-dependency.jar");
        byte[] scriptBytes = Files.readAllBytes(script);
        byte[] dependencyBytes = Files.readAllBytes(dependency);
        String expected = writeManifest(line(script) + line(dependency));

        Path directory;
        VerifiedBundle verified = verifier.verify(bundle, expected, staging);
        try (verified) {
            List<Path> classpath = verified.classpath();
            directory = classpath.getFirst().getParent();
            assertEquals(List.of(directory.resolve("z-script.jar"), directory.resolve("lib/a-dependency.jar")), classpath);
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
            assertEquals(PosixFilePermissions.fromString("r--------"), Files.getPosixFilePermissions(classpath.getFirst()));
            assertThrows(UnsupportedOperationException.class, classpath::clear);
            Files.writeString(script, "Source changed after verification");
            Files.delete(dependency);
            assertArrayEquals(scriptBytes, Files.readAllBytes(classpath.getFirst()));
            assertArrayEquals(dependencyBytes, Files.readAllBytes(classpath.getLast()));
        }
        assertFalse(Files.exists(directory));
        verified.close();
    }

    @Test
    void rejectsJarOneByteOverLimitAndRemovesPartialCopy() throws IOException {
        Path script = jar("script.jar", 128 * 1024);
        long size = Files.size(script);
        var limited = new ArtifactVerifier(size - 1, size * 2);

        assertFailure(limited, Code.ARTIFACT_TOO_LARGE, writeManifest(line(script)));
    }

    @Test
    void rejectsBundleOneByteOverLimitAndRemovesAllStagedFiles() throws IOException {
        Path script = jar("script.jar", 128 * 1024);
        Path dependency = jar("lib/dependency.jar", 128 * 1024);
        long scriptSize = Files.size(script);
        long dependencySize = Files.size(dependency);
        var limited = new ArtifactVerifier(Math.max(scriptSize, dependencySize), scriptSize + dependencySize - 1);

        assertFailure(limited, Code.ARTIFACT_TOO_LARGE, writeManifest(line(script) + line(dependency)));
    }

    @Test
    void acceptsExactJarAndBundleLimits() throws IOException {
        Path script = jar("script.jar", 128 * 1024);
        Path dependency = jar("lib/dependency.jar");
        long scriptSize = Files.size(script);
        long dependencySize = Files.size(dependency);
        var limited = new ArtifactVerifier(scriptSize, scriptSize + dependencySize);

        try (var verified = limited.verify(bundle, writeManifest(line(script) + line(dependency)), staging)) {
            assertEquals(scriptSize, Files.size(verified.classpath().getFirst()));
            assertEquals(dependencySize, Files.size(verified.classpath().getLast()));
        }
        assertEmptyStaging();
    }

    @Test
    void rejectsInvalidOrIncorrectExpectedDigest() throws IOException {
        writeManifest(line(jar("script.jar")));
        assertFailure(Code.INVALID_EXPECTED_DIGEST, "synthetic-secret-marker");
        assertFailure(Code.MANIFEST_DIGEST_MISMATCH, DIGEST);
    }

    @Test
    void rejectsMissingManifest() throws IOException {
        assertFailure(Code.MISSING_MANIFEST, DIGEST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "no-final-lf", "crlf", "bom", "blank-line", "single-space", "uppercase", "comment"})
    void rejectsMalformedManifest(String form) throws IOException {
        String valid = DIGEST + "  script.jar\n";
        String malformed = switch (form) {
            case "empty" -> "";
            case "no-final-lf" -> valid.stripTrailing();
            case "crlf" -> valid.replace("\n", "\r\n");
            case "bom" -> "\ufeff" + valid;
            case "blank-line" -> valid + "\n";
            case "single-space" -> valid.replace("  ", " ");
            case "uppercase" -> "A".repeat(64) + "  script.jar\n";
            case "comment" -> "# comment\n" + valid;
            default -> throw new AssertionError("Unknown test case");
        };
        assertFailure(Code.INVALID_MANIFEST, writeManifest(malformed));
    }

    @Test
    void rejectsMalformedUtf8AndOversizedManifest() throws IOException {
        byte[] malformed = {(byte) 0xc3, (byte) 0x28, '\n'};
        Files.write(bundle.resolve("bundle.sha256"), malformed);
        assertFailure(Code.INVALID_MANIFEST, sha256(malformed));

        byte[] oversized = new byte[256 * 1024 + 1];
        Files.write(bundle.resolve("bundle.sha256"), oversized);
        assertFailure(Code.MANIFEST_TOO_LARGE, sha256(oversized));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tmp/script.jar", "../script.jar", "lib/../script.jar", "./script.jar",
            "lib//script.jar", "lib\\script.jar", "C:/script.jar", "lib/%2e%2e/script.jar",
            "lib/*.jar", "script.txt"})
    void rejectsUnsafeManifestPaths(String path) throws IOException {
        assertFailure(Code.INVALID_BUNDLE_PATH, writeManifest(DIGEST + "  " + path + "\n"));
    }

    @Test
    void rejectsDuplicateManifestEntriesAndHardLinks() throws IOException {
        Path script = jar("script.jar");
        String entry = line(script);
        assertFailure(Code.DUPLICATE_JAR, writeManifest(entry + entry));

        Path alias = Files.createLink(bundle.resolve("alias.jar"), script);
        assertFailure(Code.DUPLICATE_JAR, writeManifest(entry + line(alias)));
    }

    @Test
    void rejectsMissingUnlistedAndModifiedJars() throws IOException {
        String absent = writeManifest(DIGEST + "  missing.jar\n");
        assertFailure(Code.MISSING_JAR, absent);

        Path script = jar("script.jar");
        String expected = writeManifest(line(script));
        Path unlisted = jar("lib/EXTRA.JAR");
        assertFailure(Code.UNLISTED_JAR, expected);
        Files.delete(unlisted);

        Files.writeString(script, "Modified after catalog publication");
        assertFailure(Code.JAR_DIGEST_MISMATCH, expected);
    }

    @Test
    void rejectsSymbolicLinkToManifestOrJar() throws IOException {
        Path external = Files.writeString(temp.resolve("outside-manifest"), DIGEST + "  script.jar\n");
        Path manifest = Files.createSymbolicLink(bundle.resolve("bundle.sha256"), external);
        assertFailure(Code.INVALID_BUNDLE_PATH, DIGEST);
        Files.delete(manifest);

        Path script = jar("script.jar");
        String expected = writeManifest(line(script));
        Path moved = Files.move(script, temp.resolve("outside.jar"));
        Files.createSymbolicLink(script, moved);
        assertFailure(Code.INVALID_BUNDLE_PATH, expected);
    }

    @Test
    void rejectsSymbolicLinkDirectoryAndBundleRootAlias() throws IOException {
        Path realDirectory = Files.createDirectory(temp.resolve("outside"));
        Files.createSymbolicLink(bundle.resolve("linked"), realDirectory);
        assertFailure(Code.INVALID_BUNDLE_PATH, writeManifest(DIGEST + "  linked/script.jar\n"));

        Path alias = Files.createSymbolicLink(temp.resolve("alias"), bundle);
        var error = assertThrows(ArtifactVerificationException.class, () -> verifier.verify(alias, DIGEST, staging));
        assertEquals(Code.INVALID_BUNDLE_PATH, error.code());
    }

    @Test
    void rejectsStagingInsidePublishedBundle() throws IOException {
        Path parent = Files.createDirectory(bundle.resolve("staging"));
        var error = assertThrows(ArtifactVerificationException.class, () -> verifier.verify(bundle, DIGEST, parent));
        assertEquals(Code.INVALID_BUNDLE_PATH, error.code());
    }

    @Test
    void rejectsInvalidJarAndJarManifestClasspath() throws IOException {
        Path invalid = Files.writeString(bundle.resolve("invalid.jar"), "Not a JAR");
        assertFailure(Code.INVALID_JAR, writeManifest(line(invalid)));
        Files.delete(invalid);

        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, "dependency.jar");
        Path script = bundle.resolve("script.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(script), manifest)) {
            output.putNextEntry(new JarEntry("fixture.txt"));
            output.write(new byte[]{1});
            output.closeEntry();
        }
        assertFailure(Code.JAR_CLASS_PATH_NOT_ALLOWED, writeManifest(line(script)));
    }

    @Test
    void rejectsCaseInsensitiveClasspathHeaderWithContinuation() throws IOException {
        Path script = bundle.resolve("script.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(script))) {
            output.putNextEntry(new JarEntry("meta-inf/manifest.mf"));
            output.write(("Manifest-Version: 1.0\r\ncLaSs-PaTh: lib/\r\n dependency.jar\r\n\r\n").getBytes(UTF_8));
            output.closeEntry();
        }
        assertFailure(Code.JAR_CLASS_PATH_NOT_ALLOWED, writeManifest(line(script)));
    }

    private void assertFailure(Code code, String expectedDigest) throws IOException {
        assertFailure(verifier, code, expectedDigest);
    }

    private void assertFailure(ArtifactVerifier verifier, Code code, String expectedDigest) throws IOException {
        var error = assertThrows(ArtifactVerificationException.class,
                () -> verifier.verify(bundle, expectedDigest, staging));
        assertEquals(code, error.code());
        assertEquals(code.name(), error.getMessage());
        assertNull(error.getCause());
        assertEmptyStaging();
    }

    private void assertEmptyStaging() throws IOException {
        try (var children = Files.list(staging)) {
            assertEquals(0, children.count(), "Staging files were left behind");
        }
    }

    private Path jar(String relative) throws IOException {
        return jar(relative, 0);
    }

    private Path jar(String relative, int paddingBytes) throws IOException {
        Path jar = bundle.resolve(relative);
        Files.createDirectories(jar.getParent());
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.setLevel(0);
            output.putNextEntry(new JarEntry("fixture.txt"));
            output.write(relative.getBytes(UTF_8));
            output.write(new byte[paddingBytes]);
            output.closeEntry();
        }
        return jar;
    }

    private String line(Path jar) throws IOException {
        return sha256(Files.readAllBytes(jar)) + "  " + bundle.relativize(jar) + "\n";
    }

    private String writeManifest(String text) throws IOException {
        byte[] bytes = text.getBytes(UTF_8);
        Files.write(bundle.resolve("bundle.sha256"), bytes);
        return sha256(bytes);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }
}
