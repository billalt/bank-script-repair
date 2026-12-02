package local.bankscriptrepair.ngwi.worker.loading;

import java.io.IOException;
import java.net.URLClassLoader;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.ngwi.worker.artifact.VerifiedBundle;
import local.bankscriptrepair.ngwi.worker.loading.BankScriptLoadingException.Code;

/** Owns the script class loader and its staged bundle. Use on the worker thread. */
public final class LoadedBankScript implements AutoCloseable {
    private final URLClassLoader loader;
    private final VerifiedBundle bundle;
    private final BankScript script;
    private boolean closed;

    LoadedBankScript(URLClassLoader loader, VerifiedBundle bundle, BankScript script) {
        this.loader = loader;
        this.bundle = bundle;
        this.script = script;
    }

    public BankScript script() {
        if (closed) {
            throw new IllegalStateException("Loaded script is closed");
        }
        return script;
    }

    @Override
    public void close() throws BankScriptLoadingException {
        if (!closed) {
            closed = true;
            closeResources(loader, bundle);
        }
    }

    static void closeResources(URLClassLoader loader, VerifiedBundle bundle) throws BankScriptLoadingException {
        boolean failed = false;
        if (loader != null) {
            try {
                loader.close();
            } catch (IOException | RuntimeException error) {
                failed = true;
            }
        }
        try {
            bundle.close();
        } catch (IOException | RuntimeException error) {
            failed = true;
        }
        if (failed) {
            throw new BankScriptLoadingException(Code.CLEANUP_FAILED);
        }
    }
}
