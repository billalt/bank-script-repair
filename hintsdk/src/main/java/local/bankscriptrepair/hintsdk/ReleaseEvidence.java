package local.bankscriptrepair.hintsdk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.FailureReason;

/** Immutable, operator-installed release attestations. Never populate this registry from a worker or Kafka record. */
public final class ReleaseEvidence {
    private static final int MAX_CATALOG_BYTES = 16 * 1024 * 1024;
    private final Map<String, Source> sources;
    private final Map<Step, FailureContext> steps;

    private record Step(String digest, String id) {}

    public record Source(String bundleDigest, String repository, String commit, String manifestSha256) {
        public Source {
            if (!hash(bundleDigest) || repository == null || !repository.matches("[a-z][a-z0-9._-]{0,63}")
                    || commit == null || !commit.matches("(?:[a-f0-9]{40}|[a-f0-9]{64})") || !hash(manifestSha256)) {
                throw new IllegalArgumentException("Invalid source attestation");
            }
        }

        /** Confirms the installed manifest is bound to the attested bundle, repository and commit. */
        public boolean verifies(byte[] manifest) {
            if (!manifestSha256.equals(sha256(manifest))) return false;
            String text = new String(manifest, StandardCharsets.US_ASCII);
            var lines = text.lines().toList();
            if (lines.size() < 2 || lines.size() > 9 || !lines.getFirst().equals(
                    "source-v1\t" + bundleDigest + "\t" + repository + "\t" + commit)) return false;
            var paths = new java.util.HashSet<String>();
            int total = 0;
            for (String line : lines.subList(1, lines.size())) {
                String[] fields = line.split("\\t", -1);
                if (fields.length != 3 || !fields[0].matches("(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,20}[A-Za-z0-9_][-A-Za-z0-9_]{0,63}\\.java")
                        || !paths.add(fields[0]) || !hash(fields[1]) || !fields[2].matches("[1-9][0-9]{0,5}")) return false;
                total += Integer.parseInt(fields[2]);
            }
            return total <= 256 * 1024;
        }
    }

    private ReleaseEvidence(Map<String, Source> sources, Map<Step, FailureContext> steps) {
        this.sources = Map.copyOf(sources);
        this.steps = Map.copyOf(steps);
    }

    public static ReleaseEvidence load(String filename) {
        if (filename.isBlank()) return new ReleaseEvidence(Map.of(), Map.of());
        var sources = new HashMap<String, Source>();
        var steps = new HashMap<Step, FailureContext>();
        try {
            var bytes = read(Path.of(filename), MAX_CATALOG_BYTES);
            new String(bytes, StandardCharsets.US_ASCII).lines()
                    .filter(line -> !line.isBlank() && !line.startsWith("#")).forEach(line -> {
                        String[] f = line.split("\\t", -1);
                        if (f.length == 5 && f[0].equals("source")) {
                            if (sources.putIfAbsent(f[1], new Source(f[1], f[2], f[3], f[4])) != null) invalid();
                        } else if (f.length == 6 && f[0].equals("step") && hash(f[1])) {
                            var context = new FailureContext(BankOperation.valueOf(f[2]), FailureReason.valueOf(f[3]),
                                    f[4], FailureContext.Category.valueOf(f[5]));
                            if (steps.putIfAbsent(new Step(f[1], context.step()),
                                    context) != null) invalid();
                        } else {
                            invalid();
                        }
                    });
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid release evidence catalog");
        }
        return new ReleaseEvidence(sources, steps);
    }

    public FailureContext classify(String digest, BankOperation operation, FailureReason reason, String step) {
        if (step == null || step.equals(policyStep(operation, reason))) {
            List<FailureContext> matches = steps.entrySet().stream()
                    .filter(entry -> entry.getKey().digest().equals(digest))
                    .map(Map.Entry::getValue)
                    .filter(context -> context.operation() == operation && context.reason() == reason).toList();
            var categories = matches.stream().map(FailureContext::category).distinct().toList();
            if (categories.size() != 1) return null;
            return new FailureContext(operation, reason, policyStep(operation, reason), categories.getFirst());
        }
        var context = steps.get(new Step(digest, step));
        return context != null && context.operation() == operation && context.reason() == reason ? context : null;
    }

    private static String policyStep(BankOperation operation, FailureReason reason) {
        return "policy." + operation.name().toLowerCase().replace('_', '-') + "."
                + reason.name().toLowerCase().replace('_', '-');
    }

    public boolean trusts(String digest, FailureContext context) {
        return context != null && context.equals(classify(digest, context.operation(), context.reason(), context.step()));
    }

    public Source source(String digest) { return sources.get(digest); }

    public static byte[] read(Path file, int limit) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a regular evidence file");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("Evidence file exceeds limit");
            return bytes;
        }
    }

    public static String sha256(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public static boolean hash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }

    private static void invalid() { throw new IllegalArgumentException("Invalid release evidence entry"); }
}
