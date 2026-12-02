package local.bankscriptrepair.ngwi.worker;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static java.lang.ProcessBuilder.Redirect.DISCARD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerMainTest {
    @Test
    void rejectsMissingBootstrapSilentlyInASeparateJvm() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(java.toString(), "-cp", classpath, WorkerMain.class.getName())
                .redirectOutput(DISCARD)
                .redirectError(DISCARD)
                .start();
        try {
            process.getOutputStream().close();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Worker did not exit");
            assertEquals(2, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Test worker did not stop");
            }
        }
    }
}
