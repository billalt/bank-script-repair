package local.bankscriptrepair.ngwi.registry;

import java.nio.file.Path;

/**
 * The artifact revision and resolved bundle directory selected for one script invocation.
 * The artifact digest is the lowercase SHA-256 of the ordered bundle.sha256 manifest.
 */
public record ScriptRegistration(
        String bankId,
        String scriptVersion,
        String implementationClass,
        String artifactRevision,
        Path bundleLocation,
        String artifactDigest) {
}
