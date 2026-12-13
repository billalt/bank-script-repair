package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.hintsdk.ReleaseEvidence;

import static org.junit.jupiter.api.Assertions.*;

class InvestigationSourceDiscoveryTest {
    @TempDir Path temporary;

    @Test void discoversPinnedReferencedClassesAsReadOnlyWithoutRewritingReleaseMetadata() throws Exception {
        Path repository = temporary.resolve("repo");
        Files.createDirectories(repository.resolve("bank-scripts/test-bank/src/main/java/example"));
        Path base = repository.resolve("bank-scripts/test-bank/src/main/java/example/Login.java");
        Path referenced = repository.resolve("bank-scripts/test-bank/src/main/java/example/FormSelectors.java");
        String baseText = "package example;\nfinal class Login { String selector = FormSelectors.LOGIN; }\n";
        String referencedText = "package example;\nfinal class FormSelectors { static final String LOGIN = \"#login\"; }\n";
        Files.writeString(base, baseText);
        Files.writeString(referenced, referencedText);
        git(repository, "init", "-q");
        git(repository, "add", "--", "bank-scripts/test-bank/src/main/java/example/Login.java",
                "bank-scripts/test-bank/src/main/java/example/FormSelectors.java");
        git(repository, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "pinned fixture");
        String commit = git(repository, "rev-parse", "HEAD").strip();

        Path manifests = temporary.resolve("manifests");
        Path blobs = temporary.resolve("blobs");
        Files.createDirectories(manifests);
        Files.createDirectories(blobs);
        String bundle = "a".repeat(64);
        String basePath = "bank-scripts/test-bank/src/main/java/example/Login.java";
        String baseDigest = sha(baseText.getBytes(StandardCharsets.UTF_8));
        byte[] manifest = ("source-v1\\t" + bundle + "\\tbank-script-repair\\t" + commit + "\\n"
                + basePath + "\\t" + baseDigest + "\\t" + baseText.getBytes(StandardCharsets.UTF_8).length + "\\n")
                .replace("\\t", "\t").replace("\\n", "\n").getBytes(StandardCharsets.US_ASCII);
        String manifestDigest = sha(manifest);
        Files.write(manifests.resolve(manifestDigest + ".tsv"), manifest);
        Files.write(blobs.resolve(baseDigest + ".java"), baseText.getBytes(StandardCharsets.UTF_8));
        Path catalog = temporary.resolve("release.tsv");
        String release = "source\\t" + bundle + "\\tbank-script-repair\\t" + commit + "\\t" + manifestDigest + "\\n";
        Files.writeString(catalog, release.replace("\\t", "\t").replace("\\n", "\n"));
        byte[] catalogBefore = Files.readAllBytes(catalog);
        byte[] manifestBefore = Files.readAllBytes(manifests.resolve(manifestDigest + ".tsv"));
        var source = new ReleaseEvidence.Source(bundle, "bank-script-repair", commit, manifestDigest);
        var evidence = new InvestigationEvidence("mock-bank:" + bundle, blobs.toString(), catalog.toString(),
                manifests.toString(), repository.toString(), null);

        List<InvestigationEvidence.Entry> entries = evidence.inventory(source);
        var discovered = entries.stream().filter(entry -> entry.path().endsWith("/FormSelectors.java")).findFirst()
                .orElseThrow();
        var editable = entries.stream().filter(entry -> entry.path().equals(basePath)).findFirst().orElseThrow();
        assertEquals("f1", discovered.id());
        assertFalse(discovered.editable());
        assertFalse(JavaRepairWorkspace.editable(discovered));
        assertTrue(JavaRepairWorkspace.editable(editable));
        assertEquals(referencedText, evidence.sourceText(discovered));
        assertArrayEquals(catalogBefore, Files.readAllBytes(catalog));
        assertArrayEquals(manifestBefore, Files.readAllBytes(manifests.resolve(manifestDigest + ".tsv")));
    }

    private static String git(Path repository, String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add("git"); command.add("-C"); command.add(repository.toString()); command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), new String(output, StandardCharsets.UTF_8));
        return new String(output, StandardCharsets.UTF_8);
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
