package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.file.Path;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

record ReviewedValidation(int version, String profile, JavaRepairWorkspace.FileChange file, String diff,
                          java.util.Map<String, String> fixtureFiles, String validatorDigest,
                          java.util.List<String> resolvedQuestions) {
    static final String SELECTOR_PATH = "infrastructure/validation/profiles/selector-v1.json";

    record Binding(String digest, ReviewedValidation contract) {}

    static Binding read(Path repository, PatchValidation.Profile profile) throws IOException {
        boolean companion = profile == PatchValidation.Profile.SELECTOR;
        var profilePath = switch (profile) {
            case SELECTOR -> SELECTOR_PATH;
            case ACCOUNTS -> "infrastructure/validation/profiles/accounts-v1.json";
            case TRANSACTIONS -> "infrastructure/validation/profiles/transactions-v1.json";
            default -> throw new IOException("Unrecognized validation profile");
        };
        var validator = switch (profile) {
            case ACCOUNTS -> "infrastructure/validation/accounts_validation.py";
            case TRANSACTIONS -> "infrastructure/validation/transactions_validation.py";
            default -> "infrastructure/validation/worker.py";
        };
        byte[] bytes = ReleaseEvidence.read(repository.resolve(profilePath), 16_384);
        var contract = FailureEvent.JSON.readValue(bytes, ReviewedValidation.class);
        if (contract.version() != 1 || !profile.name().equals(contract.profile())
                || !contract.file().path().matches("bank-scripts/[A-Za-z0-9_.-]+/src/test/java/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\\.java")
                || !FailureEvent.hash(contract.file().originalSha256()) || !FailureEvent.hash(contract.file().candidateSha256())
                || !FailureEvent.hash(contract.validatorDigest())
                || !companion && (!contract.diff().isEmpty()
                    || !contract.file().originalSha256().equals(contract.file().candidateSha256()))
                || !FailureEvent.digest(ReleaseEvidence.read(repository.resolve(validator),
                        100_000)).equals(contract.validatorDigest()))
            throw new IOException("Unrecognized validation profile");
        return new Binding(FailureEvent.digest(bytes), contract);
    }
}
