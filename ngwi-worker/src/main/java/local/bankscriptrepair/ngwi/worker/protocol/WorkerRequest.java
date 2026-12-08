package local.bankscriptrepair.ngwi.worker.protocol;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

import javax.lang.model.SourceVersion;

import com.fasterxml.jackson.annotation.JsonInclude;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;

/** A trusted request assembled by NGWI after resolving the catalog registration. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorkerRequest(
        int protocolVersion,
        UUID runId,
        ScriptIdentity script,
        String implementationClass,
        String bundleLocation,
        BankScriptConfig config,
        SnapshotEvidence.Plan evidence) {

    public static final int PROTOCOL_VERSION = 1;
    public static final int CLASSIFIED_PROTOCOL_VERSION = 2;
    public static final int TIMELINE_PROTOCOL_VERSION = 3;

    public WorkerRequest(int protocolVersion, UUID runId, ScriptIdentity script, String implementationClass,
                         String bundleLocation, BankScriptConfig config) {
        this(protocolVersion, runId, script, implementationClass, bundleLocation, config, null);
    }

    public WorkerRequest {
        requireProtocolVersion(protocolVersion);
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(script, "script");
        Objects.requireNonNull(config, "config");
        if (implementationClass == null || !implementationClass.contains(".")
                || !SourceVersion.isName(implementationClass, SourceVersion.RELEASE_21)
                || implementationClass.codePoints().anyMatch(Character::isIdentifierIgnorable)) {
            throw new IllegalArgumentException("Invalid implementation class");
        }
        if (bundleLocation == null || bundleLocation.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid bundle location");
        }
        try {
            Path path = Path.of(bundleLocation);
            if (!path.isAbsolute() || !path.normalize().toString().equals(bundleLocation)) {
                throw new IllegalArgumentException("Invalid bundle location");
            }
        } catch (InvalidPathException error) {
            throw new IllegalArgumentException("Invalid bundle location");
        }
    }

    static void requireProtocolVersion(int version) {
        if (version < PROTOCOL_VERSION || version > TIMELINE_PROTOCOL_VERSION) {
            throw new IllegalArgumentException("Unsupported worker protocol version");
        }
    }

    @Override
    public String toString() {
        return "WorkerRequest[protocolVersion=" + protocolVersion + ", runId=" + runId + "]";
    }
}
