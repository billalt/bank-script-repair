package local.bankscriptrepair.bcr.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlaywrightChromiumTest {
    @TempDir
    Path temp;

    @Test
    void usesConfiguredAbsoluteCache() throws IOException {
        Path cache = temp.resolve("browser cache");
        var environment = Map.of("PLAYWRIGHT_BROWSERS_PATH", cache.toString(), "INIT_CWD", "/other");
        assertEquals(cache, PlaywrightChromium.cacheDirectory(environment, temp, temp, null));
    }

    @Test
    void usesMacOsDefaultWhenUnsetOrEmpty() throws IOException {
        Path home = temp.resolve("home");
        Path expected = home.resolve("Library/Caches/ms-playwright");
        assertEquals(expected, PlaywrightChromium.cacheDirectory(Map.of(), home, temp, null));
        var environment = Map.of("PLAYWRIGHT_BROWSERS_PATH", "", "HOME", home.toString());
        assertEquals(expected, PlaywrightChromium.cacheDirectory(environment, temp.resolve("java-home"), temp, null));
    }

    @Test
    void resolvesRelativeCacheFromInitialOrCurrentDirectory() throws IOException {
        Path initialDirectory = temp.resolve("repo");
        Path currentDirectory = initialDirectory.resolve("bank-connectivity-worker");
        var environment = Map.of("PLAYWRIGHT_BROWSERS_PATH", ".local/../browsers",
                "INIT_CWD", initialDirectory.toString());
        assertEquals(initialDirectory.resolve("browsers"),
                PlaywrightChromium.cacheDirectory(environment, temp, currentDirectory, null));
        assertEquals(currentDirectory.resolve("browsers"), PlaywrightChromium.cacheDirectory(
                Map.of("npm_config_playwright_browsers_path", "browsers"), temp, currentDirectory, null));
    }

    @Test
    void resolvesHermeticCacheInsideThePersistentDriver() throws IOException {
        var environment = Map.of("PLAYWRIGHT_BROWSERS_PATH", "0");
        assertEquals(temp.resolve("driver/package/.local-browsers"),
                PlaywrightChromium.cacheDirectory(environment, temp, temp, "driver"));
        var failure = assertThrows(IOException.class,
                () -> PlaywrightChromium.cacheDirectory(environment, temp, temp, null));
        assertTrue(failure.getMessage().contains("PLAYWRIGHT_DRIVER_DIR"));
    }

    @Test
    void missingBrowserExplainsHowToInstallThePinnedRevision() {
        Path cache = temp.resolve("browsers");
        var failure = assertThrows(IOException.class, () -> PlaywrightChromium.requireExecutable("mac-arm64", cache));
        assertTrue(failure.getMessage().contains("revision 1255"));
        assertTrue(failure.getMessage().contains(cache.toString()));
        assertTrue(failure.getMessage().contains("README Chromium install command"));
    }

    @Test
    void locatesExecutableFromTheSelectedCache() throws IOException {
        Path cache = temp.resolve("browsers");
        Path executable = cache.resolve("chromium_headless_shell-1255/chrome-headless-shell-mac-arm64"
                + "/chrome-headless-shell");
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, "fixture");
        assertTrue(executable.toFile().setExecutable(true, true));

        assertEquals(executable.toRealPath(), PlaywrightChromium.requireExecutable("mac-arm64", cache));
    }
}
