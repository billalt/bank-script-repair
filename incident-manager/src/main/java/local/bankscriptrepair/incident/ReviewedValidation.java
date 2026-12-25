package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

record ReviewedValidation(int version, String profile, JavaRepairWorkspace.FileChange file, String diff,
                          java.util.Map<String, String> fixtureFiles, String validatorDigest,
                          java.util.List<String> resolvedQuestions) {
    static final String SELECTOR_PATH = "infrastructure/validation/profiles/selector-v1.json";

    record Binding(String digest, ReviewedValidation contract) {
        boolean matches(String recorded) {
            return digest.equals(recorded) || ("SELECTOR".equals(contract.profile())
                    && "a52fc904d7c04a11a06e846db0c2134fcfda3a4c3b68751cfe50fd8c65f3756e".equals(recorded));
        }
    }

    record NegativeContract(String operation, String failureReason, String diagnosticSelector) {}
    private record NegativeContracts(String validationProfileDigest, List<NegativeContract> scenarios) {}

    static List<NegativeContract> transactionNegativeContracts(Path repository, String profileDigest) throws IOException {
        var path = repository.resolve("infrastructure/validation/profiles/transactions-v1-negative-contracts.json");
        var config = FailureEvent.JSON.readValue(ReleaseEvidence.read(path, 4096), NegativeContracts.class);
        if (!profileDigest.equals(config.validationProfileDigest()) || config.scenarios() == null
                || config.scenarios().isEmpty() || config.scenarios().size() > 16
                || config.scenarios().stream().distinct().count() != config.scenarios().size()
                || config.scenarios().stream().anyMatch(row -> row == null || !"GET_TRANSACTIONS".equals(row.operation())
                    || row.failureReason() == null || !row.failureReason().matches("[A-Z_]{1,40}")
                    || row.diagnosticSelector() == null || !row.diagnosticSelector().matches("[.#][A-Za-z][A-Za-z0-9_-]{0,63}")))
            throw new IOException("Invalid reviewed negative contracts");
        return List.copyOf(config.scenarios());
    }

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
