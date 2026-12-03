package local.bankscriptrepair.ngwi.registry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

import javax.lang.model.SourceVersion;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class BankScriptRegistry {
    private static final int MAX_CATALOG_BYTES = 256 * 1024;
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern BUNDLE_SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final Path catalogPath;
    private final Path artifactRoot;

    public BankScriptRegistry(Path catalogPath, Path artifactRoot) {
        this.catalogPath = catalogPath.toAbsolutePath().normalize();
        try {
            this.artifactRoot = artifactRoot.toRealPath();
        } catch (IOException error) {
            throw invalid("artifact root is unavailable");
        }
        if (!Files.isDirectory(this.artifactRoot, NOFOLLOW_LINKS)) {
            throw invalid("artifact root must be a directory");
        }
    }

    public ScriptRegistration resolve(String bankId) {
        return resolve(bankId, null);
    }

    /** Exposes public catalog metadata from one validated snapshot. */
    public List<ScriptSummary> list() {
        return readCatalog().values().stream()
                .flatMap(bank -> bank.versions().values().stream().map(script -> new ScriptSummary(script.bankId(),
                        script.scriptVersion(), script.artifactRevision(), script.artifactDigest(),
                        bank.defaultVersion().equals(script.scriptVersion()))))
                .sorted(Comparator.comparing(ScriptSummary::bankId).thenComparing(ScriptSummary::scriptVersion))
                .toList();
    }

    public record ScriptSummary(String bankId, String scriptVersion, String artifactRevision, String artifactDigest,
                                boolean isDefault) {}

    /** A null version selects the bank's default. Each call reads one complete catalog snapshot. */
    public ScriptRegistration resolve(String bankId, String scriptVersion) {
        BankScripts bank = readCatalog().get(bankId);
        if (bank == null) {
            throw new NoSuchElementException("Unknown bank");
        }
        var script = bank.versions().get(scriptVersion == null ? bank.defaultVersion() : scriptVersion);
        if (script == null) {
            throw new NoSuchElementException("Unknown script version");
        }
        return script;
    }

    private Map<String, BankScripts> readCatalog() {
        if (!Files.isRegularFile(catalogPath, NOFOLLOW_LINKS)) {
            throw invalid("catalog must be a regular file");
        }
        Catalog catalog;
        try (var input = Files.newInputStream(catalogPath, NOFOLLOW_LINKS)) {
            byte[] json = input.readNBytes(MAX_CATALOG_BYTES + 1);
            if (json.length > MAX_CATALOG_BYTES) {
                throw invalid("size limit exceeded");
            }
            catalog = JSON.readValue(json, Catalog.class);
        } catch (JacksonException error) {
            throw invalid("expected the catalog JSON schema");
        } catch (IOException error) {
            throw invalid("catalog is unavailable");
        }
        if (catalog == null || catalog.banks().isEmpty()) {
            throw invalid("at least one bank is required");
        }
        if (!Files.isDirectory(artifactRoot, NOFOLLOW_LINKS)) {
            throw invalid("artifact root is unavailable");
        }

        Map<String, BankScripts> banks = new HashMap<>();
        for (BankEntry bank : catalog.banks()) {
            if (bank == null || !ID.matcher(bank.bankId()).matches()) {
                throw invalid("invalid bank ID");
            }
            if (banks.putIfAbsent(bank.bankId(), validateBank(bank)) != null) {
                throw invalid("duplicate bank ID");
            }
        }
        return banks;
    }

    private BankScripts validateBank(BankEntry bank) {
        Map<String, ScriptRegistration> versions = new HashMap<>();
        for (ScriptEntry script : bank.scripts()) {
            if (script == null || !ID.matcher(script.scriptVersion()).matches()
                    || !ID.matcher(script.artifactRevision()).matches()) {
                throw invalid("invalid script version or artifact revision");
            }
            String className = script.implementationClass();
            if (!className.contains(".") || !SourceVersion.isName(className, SourceVersion.RELEASE_21)
                    || className.codePoints().anyMatch(Character::isIdentifierIgnorable)) {
                throw invalid("invalid implementation class name");
            }
            if (!DIGEST.matcher(script.artifactDigest()).matches()) {
                throw invalid("artifact digest must be lowercase SHA-256 hex");
            }
            var registration = new ScriptRegistration(bank.bankId(), script.scriptVersion(), className,
                    script.artifactRevision(), resolveBundle(script.bundleLocation()), script.artifactDigest());
            if (versions.putIfAbsent(script.scriptVersion(), registration) != null) {
                throw invalid("duplicate script version");
            }
        }
        if (!versions.containsKey(bank.defaultVersion())) {
            throw invalid("default version must name a registered script");
        }
        return new BankScripts(bank.defaultVersion(), Map.copyOf(versions));
    }

    private Path resolveBundle(String location) {
        if (location.length() > 1024) {
            throw invalid("invalid bundle location");
        }
        Path bundle = artifactRoot;
        for (String segment : location.split("/", -1)) {
            if (!BUNDLE_SEGMENT.matcher(segment).matches()) {
                throw invalid("invalid bundle location");
            }
            bundle = bundle.resolve(segment);
            if (!Files.isDirectory(bundle, NOFOLLOW_LINKS)) {
                throw invalid("bundle path must contain only existing directories without symlinks");
            }
        }
        try {
            Path realBundle = bundle.toRealPath();
            if (!realBundle.startsWith(artifactRoot)) {
                throw invalid("bundle path escapes artifact root");
            }
            return realBundle;
        } catch (IOException error) {
            throw invalid("bundle directory is unavailable");
        }
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid script catalog: " + reason);
    }

    private record Catalog(List<BankEntry> banks) {
    }

    private record BankEntry(String bankId, String defaultVersion, List<ScriptEntry> scripts) {
    }

    private record ScriptEntry(String scriptVersion, String implementationClass, String artifactRevision,
                               String bundleLocation, String artifactDigest) {
    }

    private record BankScripts(String defaultVersion, Map<String, ScriptRegistration> versions) {
    }
}
