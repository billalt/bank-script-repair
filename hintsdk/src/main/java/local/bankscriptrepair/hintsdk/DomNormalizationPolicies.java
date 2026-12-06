package local.bankscriptrepair.hintsdk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomNormalization.Policy;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

/** Immutable, deployment-supplied policies keyed by exact artifact and page role. */
public final class DomNormalizationPolicies {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_POLICIES = 60_000;
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private final Map<Key, Policy> policies;

    private record Key(String bank, String scriptVersion, String digest, PageRole role) {}

    private DomNormalizationPolicies(Map<Key, Policy> policies) {
        this.policies = Map.copyOf(policies);
    }

    public static DomNormalizationPolicies load(String path) {
        if (path.isBlank()) return new DomNormalizationPolicies(Map.of());
        try (var input = Files.newInputStream(Path.of(path))) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("DOM normalization policy file is too large");
            return parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalArgumentException("Cannot read DOM normalization policies", error);
        }
    }

    static DomNormalizationPolicies parse(String contents) {
        var policies = new HashMap<Key, Policy>();
        contents.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).forEach(line -> {
            var fields = line.split("\\t", -1);
            if (fields.length != 10 || !ID.matcher(fields[0]).matches() || !ID.matcher(fields[1]).matches()
                    || !DIGEST.matcher(fields[2]).matches() || policies.size() >= MAX_POLICIES) {
                throw new IllegalArgumentException("Invalid DOM normalization policy entry");
            }
            PageRole role = switch (fields[3]) {
                case "ACCOUNTS" -> PageRole.ACCOUNTS;
                case "TRANSACTIONS" -> PageRole.TRANSACTIONS;
                default -> throw new IllegalArgumentException("Invalid DOM normalization policy role");
            };
            var key = new Key(fields[0], fields[1], fields[2], role);
            var profile = new Policy(fields[4], fields[5], fields[6], fields[7], fields[8], fields[9]);
            if (policies.putIfAbsent(key, profile) != null) throw new IllegalArgumentException("Duplicate DOM normalization policy");
        });
        return new DomNormalizationPolicies(policies);
    }

    public String profileId(RunIdentity run, PageRole role) {
        var key = new Key(run.bankId(), run.scriptVersion(), run.artifactDigest(), role);
        var policy = policies.get(key);
        if (policy == null) return null;
        return ReleaseEvidence.sha256(String.join("\t", "dom-profile-v1", key.bank(), key.scriptVersion(),
                key.digest(), role.name(), policy.anchorTag(), policy.anchorId(), policy.containerTag(),
                policy.itemTag(), policy.itemClass(), policy.cellTag()).getBytes(StandardCharsets.US_ASCII));
    }

    public DomNormalization.Result normalize(String html, RunIdentity run, PageRole role) {
        return DomNormalization.normalize(html, role,
                policies.get(new Key(run.bankId(), run.scriptVersion(), run.artifactDigest(), role)));
    }
}
