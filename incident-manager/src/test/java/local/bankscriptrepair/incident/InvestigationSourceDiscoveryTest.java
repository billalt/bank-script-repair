package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.FailureReason;

import static org.junit.jupiter.api.Assertions.*;

class InvestigationSourceDiscoveryTest {
    @TempDir Path temporary;

    @Test void discoversPinnedReferencedClassesAsReadOnlyWithoutRewritingReleaseMetadata() throws Exception {
        Path repository = temporary.resolve("repo");
        Files.createDirectories(repository.resolve("bank-scripts/test-bank/src/main/java/example"));
        Path base = repository.resolve("bank-scripts/test-bank/src/main/java/example/Login.java");
        Path referenced = repository.resolve("bank-scripts/test-bank/src/main/java/example/FormSelectors.java");
        Path unreferenced = repository.resolve("bank-scripts/test-bank/src/main/java/example/Unrelated.java");
        String baseText = "package example;\nfinal class Login { String selector = FormSelectors.LOGIN + OtherSelectors.LOGIN; }\n";
        String referencedText = "package example;\nfinal class FormSelectors { static final String LOGIN = \"#login\"; }\n";
        String otherText = "package example;\nfinal class OtherSelectors { static final String LOGIN = \"#other\"; }\n";
        Files.writeString(base, baseText);
        Files.writeString(referenced, referencedText);
        Files.writeString(repository.resolve("bank-scripts/test-bank/src/main/java/example/OtherSelectors.java"), otherText);
        Files.writeString(unreferenced, "package example; final class Unrelated { static final String VALUE = \"unused\"; }\n");
        git(repository, "init", "-q");
        git(repository, "add", "--", "bank-scripts/test-bank/src/main/java/example/Login.java",
                "bank-scripts/test-bank/src/main/java/example/FormSelectors.java",
                "bank-scripts/test-bank/src/main/java/example/OtherSelectors.java",
                "bank-scripts/test-bank/src/main/java/example/Unrelated.java");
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
                manifests.toString(), repository.toString(), null, 32, 4, 256 * 1024, 3600);

        List<InvestigationEvidence.Entry> entries = evidence.inventory(source);
        var discovered = entries.stream().filter(entry -> entry.path().endsWith("/FormSelectors.java")).findFirst()
                .orElseThrow();
        var editable = entries.stream().filter(entry -> entry.path().equals(basePath)).findFirst().orElseThrow();
        assertEquals("f1", discovered.id());
        assertFalse(discovered.editable());
        assertFalse(JavaRepairWorkspace.editable(discovered));
        assertTrue(JavaRepairWorkspace.editable(editable));
        assertEquals(referencedText, evidence.sourceText(discovered));
        var unreachable = evidence.resolve(new InvestigationContract.Pin(1, UUID.randomUUID(), 1, null, null, null, source),
                new InvestigationContract.Resolve("Unrelated.VALUE", editable.id()));
        assertEquals("UNRESOLVED", unreachable.status());
        assertEquals("NOT_REACHABLE_FROM_START_FILE", unreachable.inventoryStatus());
        var ambiguous = evidence.resolve(new InvestigationContract.Pin(1, UUID.randomUUID(), 1, null, null, null, source),
                new InvestigationContract.Resolve("LOGIN", editable.id()));
        assertEquals("AMBIGUOUS", ambiguous.status());
        assertArrayEquals(catalogBefore, Files.readAllBytes(catalog));
        assertArrayEquals(manifestBefore, Files.readAllBytes(manifests.resolve(manifestDigest + ".tsv")));
    }

    @Test void collectorFollowsGenericCallReferencesAndResolverReturnsPinnedCitationRanges() throws Exception {
        Path repository = temporary.resolve("resolver-repo");
        Path sourceRoot = repository.resolve("bank-scripts/test-bank/src/main/java/example");
        Files.createDirectories(sourceRoot);
        Path entry = sourceRoot.resolve("Login.java");
        Path selectors = sourceRoot.resolve("FormSelectors.java");
        var entryBuilder = new StringBuilder("package example;\nfinal class Login { String a = First.DUPLICATE; "
                + "String flow = new LoginFlow().run(); ");
        for (int i = 0; i < 28; i++) entryBuilder.append("String helper").append(i).append(" = Helper")
                .append(String.format("%02d", i)).append(".VALUE; ");
        entryBuilder.append("String late = ZZSelectors.LATE; }\n");
        String entryText = entryBuilder.toString();
        String selectorText = "package example;\nfinal class FormSelectors { static final String LOGIN = \"#entry\"; "
                + "static String find() { return LOGIN; } }\n";
        String flowText = "package example; final class LoginFlow { String run() { String note = \"}\"; "
                + "String reason = FailureReason.SELECTOR_MISMATCH.name(); return FormSelectors.LOGIN; } }\n";
        String firstText = "package example; final class First { static final String DUPLICATE = \"a\"; "
                + "String nested = Second.NEXT_ONLY; Second next; }\n";
        String secondText = "package example; final class Second { static final String DUPLICATE = \"b\"; "
                + "static final String NEXT_ONLY = \"nested\"; String cycle = First.DUPLICATE; First next; }\n";
        Files.writeString(entry, entryText);
        Files.writeString(selectors, selectorText);
        Files.writeString(sourceRoot.resolve("LoginFlow.java"), flowText);
        Files.writeString(sourceRoot.resolve("First.java"), firstText);
        Files.writeString(sourceRoot.resolve("Second.java"), secondText);
        Files.writeString(sourceRoot.resolve("ZZSelectors.java"),
                "package example; final class ZZSelectors { static final String LATE = \"#late\"; }\n");
        Files.writeString(sourceRoot.resolve("AliasSelectors.java"),
                "package example; final class AliasSelectors { static final String VALUE = \"alias-value\"; }\n");
        for (int i = 0; i < 28; i++) Files.writeString(sourceRoot.resolve("Helper" + String.format("%02d", i) + ".java"),
                "package example; final class Helper" + String.format("%02d", i) + " { static final String VALUE = \"v\"; }\n");
        git(repository, "init", "-q");
        git(repository, "add", "--", "bank-scripts/test-bank/src/main/java/example");
        git(repository, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "resolver fixture");
        String commit = git(repository, "rev-parse", "HEAD").strip();
        Path manifests = temporary.resolve("resolver-manifests");
        Path blobs = temporary.resolve("resolver-blobs");
        Files.createDirectories(manifests);
        Files.createDirectories(blobs);
        String bundle = "b".repeat(64);
        String path = "bank-scripts/test-bank/src/main/java/example/Login.java";
        byte[] bytes = entryText.getBytes(StandardCharsets.UTF_8);
        String manifest = "source-v1\t" + bundle + "\tbank-script-repair\t" + commit + "\n" + path + "\t"
                + sha(bytes) + "\t" + bytes.length + "\n";
        String manifestDigest = sha(manifest.getBytes(StandardCharsets.US_ASCII));
        Files.writeString(manifests.resolve(manifestDigest + ".tsv"), manifest);
        Files.write(blobs.resolve(sha(bytes) + ".java"), bytes);
        Path catalog = temporary.resolve("resolver-release.tsv");
        Files.writeString(catalog, "source\t" + bundle + "\tbank-script-repair\t" + commit + "\t" + manifestDigest + "\n");
        var evidence = new InvestigationEvidence("test-bank:" + bundle, blobs.toString(), catalog.toString(),
                manifests.toString(), repository.toString(), null, 32, 4, 256 * 1024, 3600);
        var source = new ReleaseEvidence.Source(bundle, "bank-script-repair", commit, manifestDigest);
        var run = new local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity(UUID.randomUUID(), "test-bank", "v1",
                "revision", "c".repeat(64));
        var ref = new EvidenceReference(run, 0, 1, 0, local.bankscriptrepair.bankscript.api.BankOperation.LOGIN,
                local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole.LOGIN_FORM,
                local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome.FAILURE,
                "d".repeat(64), "e".repeat(64), 1);
        var classification = new FailureContext(BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH,
                "login.selector", FailureContext.Category.LAYOUT_CANDIDATE);
        var pin = new InvestigationContract.Pin(1, UUID.randomUUID(), 1, ref, null, classification, source);

        var root = evidence.inventory(source).getFirst();
        var resolved = evidence.resolve(pin, new InvestigationContract.Resolve("FormSelectors.LOGIN", root.id()));
        assertEquals("RESOLVED", resolved.status(), resolved.toString());
        assertEquals("FormSelectors.java", Path.of(resolved.candidates().getFirst().path()).getFileName().toString());
        assertTrue(resolved.sourceRanges().getFirst().first() <= 2 && resolved.sourceRanges().getFirst().last() >= 2);
        assertFalse(resolved.candidates().getFirst().editable());
        assertEquals("RESOLVED", evidence.resolve(pin,
                new InvestigationContract.Resolve("FormSelectors.LOGIN", root.id())).status(),
                "The resolver must follow the entry-to-service-to-constant source path");
        assertEquals("RESOLVED", evidence.resolve(pin,
                new InvestigationContract.Resolve("FormSelectors.find", root.id())).status());
        var packet = evidence.collect(pin);
        assertEquals("READY", packet.status());
        var trustedSnapshot = new InvestigationEvidence.Collected("c2", "SNAPSHOT", "OK", commit,
                manifestDigest, "d".repeat(64), null, 0, 0, FailureEvent.JSON.valueToTree(java.util.Map.of(
                "selectorTokens", List.of(java.util.Map.of("token", "late", "provenance", "TRUSTED_LITERAL"),
                        java.util.Map.of("token", "alias-value", "provenance", "SANITIZED_ALIAS"),
                        java.util.Map.of("token", "unknown-value", "provenance", "UNKNOWN")))));
        var prioritized = evidence.trustedLiteralVisits(List.of(trustedSnapshot), source, evidence.inventory(source));
        assertTrue(prioritized.stream().anyMatch(visit -> visit.file().path().endsWith("/ZZSelectors.java")),
                "Trusted literals should prioritize their pinned Java declaration");
        assertFalse(prioritized.stream().anyMatch(visit -> visit.file().path().endsWith("/AliasSelectors.java")),
                "Aliases and unknown provenance must not trigger source prioritization");
        assertTrue(packet.items().stream().filter(item -> item.kind().equals("SOURCE"))
                        .anyMatch(item -> item.data().path("role").asText().equals("REFERENCED_DECLARATION")
                                && item.data().path("file").path("path").asText().endsWith("/LoginFlow.java")
                                && item.data().path("lines").toString().contains("FormSelectors.LOGIN")),
                "The stack entry must lead into its invoked method before unrelated references are expanded: "
                        + packet.items().stream().filter(item -> item.kind().equals("SOURCE")).map(item -> item.file() + ":" + item.data()).toList());
        assertTrue(FailureEvent.JSON.writeValueAsBytes(packet).length <= 10_000,
                "Compact packet encoding must leave room for PostgreSQL jsonb serialization");
        assertTrue(packet.items().stream().filter(item -> item.kind().equals("SOURCE"))
                        .anyMatch(item -> item.data().toString().contains("ZZSelectors")),
                "Qualified constant references should be collected before unrelated declarations");
        assertTrue(packet.items().stream().filter(item -> item.kind().equals("SOURCE"))
                        .anyMatch(item -> item.data().toString().contains("FormSelectors.LOGIN")),
                "The collected call path must retain the referenced selector declaration path");
        var constant = packet.items().stream().filter(item -> item.kind().equals("SOURCE")
                && item.file() != null && item.file().equals(resolved.candidates().getFirst().id())).findFirst().orElseThrow();
        assertTrue(constant.data().toString().contains("LOGIN"));
        assertEquals(packet.digest(), InvestigationEvidence.packetDigest(packet));
        var roundTrip = FailureEvent.JSON.readValue(FailureEvent.JSON.writeValueAsString(packet), InvestigationEvidence.Packet.class);
        assertEquals(packet.digest(), InvestigationEvidence.packetDigest(roundTrip));
        assertEquals("OUTSIDE_AUTHORIZED_SOURCE", evidence.resolve(pin,
                new InvestigationContract.Resolve("LOGIN", "f99")).status());
        assertEquals("UNRESOLVED", evidence.resolve(pin,
                new InvestigationContract.Resolve("FormSelectors.Missing", root.id())).status());
        assertEquals("AMBIGUOUS", evidence.resolve(pin,
                new InvestigationContract.Resolve("DUPLICATE", root.id())).status());
        var late = evidence.resolve(pin, new InvestigationContract.Resolve("ZZSelectors.LATE", root.id()));
        assertEquals("RESOLVED", late.status());
        assertEquals("DISCOVERED_IN_AUTHORIZED_PIN", late.inventoryStatus());
        var bounded = new InvestigationEvidence("test-bank:" + bundle, blobs.toString(), catalog.toString(),
                manifests.toString(), repository.toString(), null, 32, 1, 256 * 1024, 3600);
        assertEquals("BOUNDS_EXCEEDED", bounded.resolve(pin,
                new InvestigationContract.Resolve("NEXT_ONLY", root.id())).status());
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
