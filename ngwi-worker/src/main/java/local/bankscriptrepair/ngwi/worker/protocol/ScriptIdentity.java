package local.bankscriptrepair.ngwi.worker.protocol;

import java.util.regex.Pattern;

/** The catalog registration pinned for both messages of one run. */
public record ScriptIdentity(String bankId, String scriptVersion, String artifactRevision, String artifactDigest) {
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public ScriptIdentity {
        if (bankId == null || !ID.matcher(bankId).matches()
                || scriptVersion == null || !ID.matcher(scriptVersion).matches()
                || artifactRevision == null || !ID.matcher(artifactRevision).matches()
                || artifactDigest == null || !DIGEST.matcher(artifactDigest).matches()) {
            throw new IllegalArgumentException("Invalid script identity");
        }
    }

    @Override
    public String toString() {
        return "ScriptIdentity[redacted]";
    }
}
