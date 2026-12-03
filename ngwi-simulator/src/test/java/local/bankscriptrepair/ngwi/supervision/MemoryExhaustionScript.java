package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;

/** Synthetic Docker fixture. The private tmpfs charges the writes to the container's cgroup. */
public final class MemoryExhaustionScript implements BankScript {
    @Override
    public BankSnapshot run(BankScriptConfig config) {
        try {
            new ProcessBuilder("/bin/dd", "if=/dev/zero", "of=/tmp/pressure", "bs=1M", "count=256")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start().waitFor();
        } catch (IOException error) {
            throw new IllegalStateException("Could not start the pressure fixture", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted pressure fixture", error);
        }
        throw new IllegalStateException("Pressure fixture stopped");
    }
}
