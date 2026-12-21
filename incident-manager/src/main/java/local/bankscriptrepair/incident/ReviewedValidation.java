package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.file.Path;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

record ReviewedValidation(int version, String profile, JavaRepairWorkspace.FileChange file, String diff,
                          java.util.Map<String, String> fixtureFiles, String validatorDigest,
                          java.util.List<String> resolvedQuestions) {
    static final String SELECTOR_PATH = "infrastructure/validation/profiles/selector-v1.json";

    record Binding(String digest, ReviewedValidation contract) {}

    static Binding read(Path repository) throws IOException {
        byte[] bytes = ReleaseEvidence.read(repository.resolve(SELECTOR_PATH), 16_384);
        var contract = FailureEvent.JSON.readValue(bytes, ReviewedValidation.class);
        if (contract.version() != 1 || !"SELECTOR".equals(contract.profile())
                || !contract.file().path().matches("bank-scripts/[A-Za-z0-9_.-]+/src/test/java/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\\.java")
                || !FailureEvent.hash(contract.file().originalSha256()) || !FailureEvent.hash(contract.file().candidateSha256())
                || !FailureEvent.hash(contract.validatorDigest())
                || !FailureEvent.digest(ReleaseEvidence.read(repository.resolve("infrastructure/validation/worker.py"),
                        100_000)).equals(contract.validatorDigest()))
            throw new IOException("Unrecognized validation profile");
        return new Binding(FailureEvent.digest(bytes), contract);
    }
}
