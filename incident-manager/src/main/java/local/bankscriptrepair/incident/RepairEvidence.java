package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.ReleaseEvidence;

/** Operator-signed policy and a read-only, digest-addressed release inventory. */
@Component
class RepairEvidence {
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern PATH = Pattern.compile("(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,16}src/main/java/(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,16}[A-Za-z0-9_][-A-Za-z0-9_]{0,63}\\.java");
    private static final Pattern LOCATOR_LINE = Pattern.compile(
            "[ \\t]*(?:(?:public |private |protected )?static final String [A-Z][A-Z0-9_]{0,63} = \"#%s\";|"
            + "(?:return |(?:var|Locator) [A-Za-z][A-Za-z0-9_]{0,63} = )?page\\.locator\\(\"#%s\"\\);)");
    private final Map<Key, Policy> policies;
    private final ReleaseEvidence releases;
    private final Path manifests;
    private final Path blobs;

    record Key(String bank, String artifact, String manifest, String operation, String role, String step) {}
    record Policy(Key key, String path, int line, String oldId, String newId, String tag, String digest) {}
    record Material(DiagnosisInput input, String inputDigest, String policyDigest, String viewDigest, byte[] baseline,
                    byte[] failure, byte[] manifest, byte[] source, String sourceDigest, String path,
                    int line, String oldId, String newId, String tag, boolean repairable) {}
    record Patch(String sourceDigest, String patchDigest, String diff) {}

    RepairEvidence(@Value("${incident.repair.enabled:false}") boolean enabled,
                   @Value("${incident.repair.policy:}") String policy,
                   @Value("${incident.repair.signature:}") String signature,
                   @Value("${incident.repair.public-key:}") String key,
                   @Value("${failure.release-catalog:}") String catalog,
                   @Value("${failure.source-manifests:}") String manifests,
                   @Value("${incident.repair.blobs:}") String blobs) {
        this.manifests = Path.of(manifests);
        this.blobs = Path.of(blobs);
        this.releases = ReleaseEvidence.load(enabled ? catalog : "");
        this.policies = enabled ? readPolicies(policy, signature, key) : Map.of();
        if (enabled && (manifests.isBlank() || blobs.isBlank() || catalog.isBlank())) {
            throw new IllegalArgumentException("Missing repair release inventory");
        }
    }

    private static Map<Key, Policy> readPolicies(String path, String signature, String key) {
        try {
            byte[] data = ReleaseEvidence.read(Path.of(path), 1024 * 1024);
            var verifier = Signature.getInstance("Ed25519");
            var publicKey = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(key)));
            verifier.initVerify(publicKey);
            verifier.update(data);
            if (!verifier.verify(ReleaseEvidence.read(Path.of(signature), 64))) throw invalid();
            var entries = new HashMap<Key, Policy>();
            for (String line : new String(data, StandardCharsets.US_ASCII).lines().toList()) {
                String[] f = line.split("\\t", -1);
                if (f.length != 11 || !FailureEvent.ID.matcher(f[0]).matches() || !ReleaseEvidence.hash(f[1])
                        || !ReleaseEvidence.hash(f[2]) || !PATH.matcher(f[6]).matches()
                        || !f[7].matches("[1-9][0-9]{0,5}") || !literal(f[8]) || !literal(f[9])
                        || f[8].equals(f[9]) || !f[10].matches("[a-z][a-z0-9-]{0,15}")) throw invalid();
                var scope = new Key(f[0], f[1], f[2], f[3], f[4], f[5]);
                var policy = new Policy(scope, f[6], Integer.parseInt(f[7]), f[8], f[9], f[10],
                        digest(line.getBytes(StandardCharsets.US_ASCII)));
                if (entries.putIfAbsent(scope, policy) != null) throw invalid();
            }
            return Map.copyOf(entries);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid signed repair policy");
        }
    }

    Policy policy(DiagnosisInput input) {
        var pin = input.failure();
        var scope = new Key(pin.run().bankId(), pin.run().artifactDigest(), input.source().manifestSha256(),
                pin.operation().name(), pin.pageRole().name(), input.failureContext().step());
        Policy policy = policies.get(scope);
        return policy != null && input.source().equals(releases.source(scope.artifact()))
                && releases.trusts(scope.artifact(), input.failureContext()) ? policy : null;
    }

    Material open(DiagnosisInput input, String inputDigest, String policyDigest, SnapshotEvidenceClient snapshots)
            throws IOException, InterruptedException {
        var policy = policy(input);
        if (policy == null || !policy.digest().equals(policyDigest) || !input.baseline().baselineFor(input.failure())
                || !input.failure().outcome().name().equals("FAILURE")) throw invalid();
        var sourceRef = input.source();
        byte[] manifest = ReleaseEvidence.read(manifests.resolve(sourceRef.manifestSha256() + ".tsv"), 8192);
        if (!sourceRef.verifies(manifest)) throw invalid();
        String[] entry = new String(manifest, StandardCharsets.US_ASCII).lines().skip(1)
                .map(line -> line.split("\\t", -1)).filter(fields -> fields[0].equals(policy.path()))
                .findFirst().orElseThrow(RepairEvidence::invalid);
        int bytes = Integer.parseInt(entry[2]);
        byte[] source = ReleaseEvidence.read(blobs.resolve(entry[1] + ".java"), bytes);
        if (source.length != bytes || !digest(source).equals(entry[1])) throw invalid();

        byte[] baseline = snapshots.verifiedHtml(input.baseline());
        byte[] failure = snapshots.verifiedHtml(input.failure());
        boolean repairable = locatorLine(source, policy.line(), policy.oldId())
                && idCount(baseline, policy.oldId(), null) == 1 && idCount(baseline, policy.oldId(), policy.tag()) == 1
                && idCount(baseline, policy.newId(), null) == 0 && idCount(failure, policy.oldId(), null) == 0
                && idCount(failure, policy.newId(), null) == 1 && idCount(failure, policy.newId(), policy.tag()) == 1;
        String view = digest(("repair-view-v1\n" + inputDigest + "\n" + policyDigest).getBytes(StandardCharsets.US_ASCII));
        return new Material(input, inputDigest, policyDigest, view, baseline, failure, manifest, source, entry[1],
                policy.path(), policy.line(), policy.oldId(), policy.newId(), policy.tag(), repairable);
    }

    static int idCount(byte[] html, String id, String tag) {
        // Snapshot Service supplies canonical HTML. The sanitizer always renders id before class and name.
        String name = tag == null ? "[a-z][a-z0-9-]*" : Pattern.quote(tag);
        var matcher = Pattern.compile("<" + name + " id=\""
                + Pattern.quote(id) + "\"(?= |>)").matcher(new String(html, StandardCharsets.US_ASCII));
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }

    static Patch patch(Material material) {
        if (!material.repairable() || !locatorLine(material.source(), material.line(), material.oldId())) throw invalid();
        String oldLine = line(material.source(), material.line());
        String newLine = oldLine.replace("\"#" + material.oldId() + "\"", "\"#" + material.newId() + "\"");
        int index = material.line();
        String diff = "--- a/" + material.path() + "\n+++ b/" + material.path() + "\n@@ -" + index
                + " +"+ index + " @@\n-" + oldLine + "\n+" + newLine + "\n";
        if (diff.getBytes(StandardCharsets.UTF_8).length > 8192) throw invalid();
        return new Patch(material.sourceDigest(), digest(diff.getBytes(StandardCharsets.UTF_8)), diff);
    }

    private static String line(byte[] source, int number) {
        String[] lines = new String(source, StandardCharsets.UTF_8).split("\n", -1);
        return number > 0 && number < lines.length ? lines[number - 1] : "";
    }

    private static boolean locatorLine(byte[] source, int number, String id) {
        String line = line(source, number);
        if (line.length() > 1024) return false;
        String token = Pattern.quote(id);
        return Pattern.compile(LOCATOR_LINE.pattern().formatted(token, token)).matcher(line).matches();
    }

    private static boolean literal(String id) {
        return ID.matcher(id).matches() && !id.toLowerCase(java.util.Locale.ROOT).startsWith("ngwi-alias-");
    }

    static String digest(byte[] bytes) { return ReleaseEvidence.sha256(bytes); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Unverified repair evidence"); }
}
