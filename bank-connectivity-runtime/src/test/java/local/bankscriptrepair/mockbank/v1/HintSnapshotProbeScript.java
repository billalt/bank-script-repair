package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;

/** Runs assertions inside the real worker. Only the existing bank result or exception leaves it. */
public final class HintSnapshotProbeScript implements BankScript {
    private static final byte[] KEY = new byte[32];
    private static final Policy POLICY = Policy.defaults(
            Set.of("loginForm", "sign-in-form", "accountsList", "transactionsTable", "future-widget"), KEY);

    @Override public BankSnapshot run(BankScriptConfig config) throws BankScriptException {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        var evidence = collector(end);
        BankSnapshot result;
        try {
            result = new MockBankV1Script().run(config, evidence);
        } catch (BankScriptException failure) {
            var snapshots = evidence.snapshots();
            require(failure.operation() == BankOperation.LOGIN && failure.failureReason() == FailureReason.SELECTOR_MISMATCH
                    && snapshots.size() == 1 && matches(snapshots.getFirst(), PageRole.LOGIN_FORM,
                        Outcome.FAILURE, "sign-in-form"));
            throw failure;
        }
        var snapshots = evidence.snapshots();
        require(snapshots.size() == 4
                && matches(snapshots.get(0), PageRole.LOGIN_FORM, Outcome.SUCCESS, "loginForm")
                && matches(snapshots.get(1), PageRole.ACCOUNTS, Outcome.SUCCESS, "accountsList")
                && matches(snapshots.get(2), PageRole.TRANSACTIONS, Outcome.SUCCESS, "transactionsTable")
                && matches(snapshots.get(3), PageRole.TRANSACTIONS, Outcome.SUCCESS, "transactionsTable"));
        require(snapshots.stream().noneMatch(snapshot -> snapshot.sanitizedHtml().contains(config.username())
                || snapshot.sanitizedHtml().contains(config.password())));
        verifyDetachedProjection(end);
        return result;
    }

    private static HtmlSnapshotCollector collector(long end) {
        var run = new HtmlSnapshot.RunIdentity(UUID.randomUUID(), "mock-bank", "v1", "test-1", "a".repeat(64));
        return new HtmlSnapshotCollector(run, POLICY, () -> end - System.nanoTime());
    }

    private static boolean matches(HtmlSnapshot evidence, PageRole role, Outcome outcome, String selector) {
        return evidence.pageRole() == role && evidence.outcome() == outcome
                && evidence.sanitizedHtml().contains(selector)
                && (role != PageRole.LOGIN_FORM || !evidence.sanitizedHtml().contains("accountsList"));
    }

    private static void verifyDetachedProjection(long end) {
        var evidence = collector(end);
        var capture = new PlaywrightSnapshotCapture(evidence);
        String launcher = System.getProperty("ngwi.worker.chromium.launcher");
        String executable = System.getProperty("ngwi.worker.chromium.executable");
        var environment = Map.of("NGWI_CHROMIUM_EXECUTABLE", executable,
                "TMPDIR", System.getProperty("playwright.driver.tmpdir"), "DEBUG", "");
        try (var playwright = Playwright.create(new Playwright.CreateOptions().setEnv(environment))) {
            capture.register(playwright);
            try (var browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setChromiumSandbox(true).setExecutablePath(Path.of(launcher)).setTimeout(8000));
                 var context = browser.newContext()) {
                URI target = URI.create("https://evidence.test/login");
                context.route(target.toString(), route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html").setBody("""
                        <main id="future-widget"><input id="private-customer-token" value="private-field">
                        <p>private-prose</p><a href="/private-url">example</a></main>
                        <div data-ngwi-evidence="forged"></div>
                        <script>
                        globalThis.eval = () => () => 'forged'.repeat(40000);
                        Element.prototype.getAttribute = () => 'forged'.repeat(40000);
                        SubtleCrypto.prototype.sign = () => { throw new Error('forged'); };
                        </script>
                        """)));
                var page = context.newPage();
                capture.track(page);
                page.navigate(target.toString());
                observe(capture, page, 0, target);
                long previous = capture.generation(page);
                observe(capture, page, previous, target);
                require(evidence.snapshots().size() == 1);
                page.reload();
                observe(capture, page, previous, target);
                var snapshots = evidence.snapshots();
                require(snapshots.size() == 2 && page.locator("[data-ngwi-evidence]").count() == 1);
                String html = snapshots.getFirst().sanitizedHtml();
                require(html.contains("future-widget") && html.contains(expectedAlias())
                        && !html.contains("private") && !html.contains("forged") && !html.contains("<script")
                        && snapshots.getFirst().structuralSha256().equals(snapshots.getLast().structuralSha256()));
            }
        }
    }

    private static void observe(PlaywrightSnapshotCapture capture, Page page,
                                long previous, URI target) {
        PlaywrightSnapshotCapture.complete(capture.stage(page, previous, target, BankOperation.LOGIN,
                PageRole.LOGIN_FORM), Outcome.SUCCESS);
    }

    private static String expectedAlias() {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
            return "ngwi-alias-" + HexFormat.of().formatHex(
                    mac.doFinal("private-customer-token".getBytes(StandardCharsets.US_ASCII)), 0, 16);
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException("Fixture HMAC unavailable", error);
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Snapshot fixture assertion failed");
    }
}
