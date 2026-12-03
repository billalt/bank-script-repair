package local.bankscriptrepair.ngwi.supervision;

import java.util.Optional;

import local.bankscriptrepair.bankscript.api.BankOperation;

/** One reservation per versioned artifact and operation until delivery or release. */
public interface SnapshotSampler {
    record Key(String bankId, String scriptVersion, String artifactDigest, BankOperation operation) {}

    Optional<Reservation> reserve(Key key);

    interface Reservation extends AutoCloseable {
        void delivered();
        @Override void close();
    }
}
