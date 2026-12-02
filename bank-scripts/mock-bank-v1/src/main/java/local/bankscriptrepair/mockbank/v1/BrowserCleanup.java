package local.bankscriptrepair.mockbank.v1;

import java.util.EnumSet;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.FailureReason;

final class BrowserCleanup {
    private final EnumSet<CleanupResource> failures = EnumSet.noneOf(CleanupResource.class);

    void attempt(CleanupResource resource, Runnable close) {
        try {
            close.run();
        } catch (RuntimeException error) {
            failures.add(resource);
        }
    }

    void finish(Throwable primary) throws BankScriptException {
        if (failures.isEmpty()) {
            return;
        }
        if (primary instanceof BankScriptException scriptFailure) {
            failures.forEach(scriptFailure::recordCleanupFailure);
            return;
        }

        var cleanupFailure = new BankScriptException("mock-bank", "v1", BankOperation.CLEANUP,
                null, FailureReason.CLEANUP_FAILED, null);
        failures.forEach(cleanupFailure::recordCleanupFailure);
        if (primary != null) {
            primary.addSuppressed(cleanupFailure);
        } else {
            throw cleanupFailure;
        }
    }
}
