package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;

/** Runs longer than the supervisor deadline and marks entry inside the private worker tmpfs. */
public final class DeadlineScript implements BankScript {
    static final String READY_FILE = "/tmp/ngwi-deadline-ready";

    @Override
    public BankSnapshot run(BankScriptConfig config) {
        try {
            Files.createFile(Path.of(READY_FILE));
            Thread.sleep(Duration.ofSeconds(45));
        } catch (IOException error) {
            throw new IllegalStateException("Could not mark deadline fixture entry", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Deadline fixture interrupted", error);
        }
        throw new IllegalStateException("Deadline fixture outlived the supervisor deadline");
    }
}
