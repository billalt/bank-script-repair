package local.bankscriptrepair.ngwi.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/** Browser lookup for the macOS worker integration tests. */
final class PlaywrightChromium {
    // Revision from browsers.json in the pinned Playwright 1.65.1 driver.
    private static final String HEADLESS_SHELL_DIRECTORY = "chromium_headless_shell-1255";

    private PlaywrightChromium() {
    }

    static Path requireExecutable(String platform, Path cache) throws IOException {
        Path executable = cache.resolve(HEADLESS_SHELL_DIRECTORY)
                .resolve("chrome-headless-shell-" + platform)
                .resolve("chrome-headless-shell");
        if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
            throw new IOException("Playwright 1.65.1 Chromium headless shell (revision 1255) is missing or"
                    + " not executable at " + executable + ". Run the README Chromium install command with the"
                    + " same browser cache settings.");
        }
        return executable.toRealPath();
    }

    static Path cacheDirectory(Map<String, String> environment, Path home, Path workingDirectory,
            String driverDirectory) throws IOException {
        String configured = setting(environment, "PLAYWRIGHT_BROWSERS_PATH");
        if ("0".equals(configured)) {
            if (driverDirectory == null || driverDirectory.isEmpty()) {
                throw new IOException("PLAYWRIGHT_BROWSERS_PATH=0 requires a persistent Playwright driver."
                        + " Set PLAYWRIGHT_DRIVER_DIR as described in the README.");
            }
            return workingDirectory.resolve(driverDirectory).resolve("package/.local-browsers");
        }
        if (configured == null || configured.isEmpty()) {
            String configuredHome = environment.get("HOME");
            Path effectiveHome = configuredHome == null || configuredHome.isEmpty() ? home : Path.of(configuredHome);
            return effectiveHome.resolve("Library/Caches/ms-playwright");
        }
        Path path = Path.of(configured);
        if (path.isAbsolute()) {
            return path;
        }
        String initialDirectory = setting(environment, "INIT_CWD");
        Path base = initialDirectory == null || initialDirectory.isEmpty()
                ? workingDirectory : workingDirectory.resolve(initialDirectory);
        return base.resolve(path).normalize();
    }

    private static String setting(Map<String, String> environment, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return environment.getOrDefault(name,
                environment.getOrDefault("npm_config_" + lower, environment.get("npm_package_config_" + lower)));
    }
}
