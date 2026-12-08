package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Selectors;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Pending;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.FrameRole;
import local.bankscriptrepair.hintsdk.DomSanitizer;

/** Owns the passive navigation counters and reads the detached projection on the Playwright thread. */
final class PlaywrightSnapshotCapture {
    static final PlaywrightSnapshotCapture DISABLED = new PlaywrightSnapshotCapture(BankOperationObserver.DISABLED);
    private static final String ENGINE = "ngwi_html";
    private final Thread owner = Thread.currentThread();
    private final BankOperationObserver observer;
    private final Map<Page, Document> documents = new IdentityHashMap<>();
    private boolean registered;
    private long attempt;
    private int documentSequence;

    PlaywrightSnapshotCapture(BankOperationObserver observer) {
        this.observer = observer;
    }

    void register(Playwright playwright) {
        if (observer == BankOperationObserver.DISABLED) return;
        try {
            String debug = System.getenv("DEBUG");
            if (debug != null && !debug.isBlank()) return;
            observer.policy().ifPresent(policy -> {
                playwright.selectors().register(ENGINE, DomSanitizer.selectorSource(policy),
                        new Selectors.RegisterOptions().setContentScript(true));
                registered = true;
            });
        } catch (RuntimeException | LinkageError ignored) {
            registered = false;
        }
    }

    void track(Page page) {
        if (!registered) return;
        try {
            var document = new Document();
            page.onFrameNavigated(frame -> {
                boolean main = frame == page.mainFrame();
                if (main) {
                    document.generation++;
                    if (documentSequence < 65535) document.sequence = ++documentSequence;
                }
                emit(document, main ? FrameRole.MAIN : FrameRole.CHILD, EvidenceKind.DOCUMENT_CHANGED, null);
            });
            documents.put(page, document);
        } catch (RuntimeException ignored) {
            // Missing tracking makes this page ineligible for capture.
        }
    }

    void forget(Page page) {
        if (registered) documents.remove(page);
    }

    long generation(Page page) {
        var document = documents.get(page);
        return document == null ? 0 : document.generation;
    }

    void signal(Page page, BankOperation operation, PageRole role, EvidenceKind kind, Integer count) {
        if (!registered) return;
        var document = documents.get(page);
        if (document == null) return;
        document.operation = operation;
        document.role = role;
        emit(document, FrameRole.MAIN, kind, count);
    }

    private void emit(Document document, FrameRole frame, EvidenceKind kind, Integer count) {
        if (document.operation == null) return;
        try {
            observer.telemetry(document.operation, document.role, frame, document.sequence, kind, count);
        } catch (RuntimeException | LinkageError ignored) {
            // Optional hooks must not interfere with Playwright.
        }
    }

    Pending stage(Page page, long previousGeneration, URI expected, BankOperation operation, PageRole role) {
        return stage(page, previousGeneration, expected, operation, role, Outcome.SUCCESS);
    }

    Pending stage(Page page, long previousGeneration, URI expected, BankOperation operation, PageRole role,
                  Outcome intended) {
        if (!registered || page == null) return Pending.NONE;
        try {
            var document = documents.get(page);
            if (document == null || document.generation <= previousGeneration || page.isClosed()
                    || !BankUrls.matchesUrl(page.url(), expected)) {
                signal(page, operation, role, EvidenceKind.CAPTURE_UNAVAILABLE, null);
                return Pending.NONE;
            }
            long generation = document.generation;
            return observer.capture(operation, role, intended, document.sequence,
                    budget -> read(page, expected, document, generation, budget));
        } catch (RuntimeException | LinkageError ignored) {
            return Pending.NONE;
        }
    }

    static void complete(Pending pending, Outcome outcome) {
        try {
            pending.complete(outcome);
        } catch (RuntimeException | LinkageError ignored) {
            // Evidence failures do not replace the operation outcome.
        }
    }

    private Optional<String> read(Page page, URI expected, Document document, long generation, Duration budget) {
        if (Thread.currentThread() != owner || budget.toMillis() < 1 || budget.toMillis() > 1000
                || document.generation != generation
                || page.isClosed() || !BankUrls.matchesUrl(page.url(), expected)) {
            return Optional.empty();
        }
        long start = System.nanoTime();
        String request = Long.toUnsignedString(++attempt, 16) + ":" + budget.toMillis();
        // A compound selector can make Playwright choose the page world. Use this engine alone.
        String projection = page.locator(ENGINE + "=" + request).getAttribute("data-ngwi-evidence",
                new Locator.GetAttributeOptions().setTimeout(budget.toMillis()));
        return System.nanoTime() - start < budget.toNanos()
                && document.generation == generation && !page.isClosed() && BankUrls.matchesUrl(page.url(), expected)
                ? Optional.ofNullable(projection) : Optional.empty();
    }

    private static final class Document {
        long generation;
        int sequence;
        BankOperation operation;
        PageRole role;
    }
}
