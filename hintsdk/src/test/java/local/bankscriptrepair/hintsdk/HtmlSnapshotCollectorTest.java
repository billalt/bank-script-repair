package local.bankscriptrepair.hintsdk;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.FrameRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;

import static org.junit.jupiter.api.Assertions.*;

class HtmlSnapshotCollectorTest {
    private static final HtmlSnapshot.RunIdentity RUN = new HtmlSnapshot.RunIdentity(UUID.randomUUID(), "mock-bank",
            "v1", "test-1", "a".repeat(64));
    private static final Policy DEFAULT = Policy.defaults(Set.of("new-form", "known", "__KEY__"), new byte[32]);
    private static final String BODY = "0\tbody\t\t\t";
    private static final String FORM = BODY + "\n1\tform\tnew-form\t\t";
    private static final long PLENTY = Duration.ofSeconds(5).toNanos();

    @Test void distinguishesApprovedLiteralsFromAliasesOnlyUnderVerifiedSelectorPolicy() {
        String alias = "ngwi-alias-" + "a".repeat(32);
        String html = DomSanitizer.render(BODY + "\n1\tinput\tnew-form\tknown " + alias + "\t", DEFAULT);
        assertNotNull(html);
        assertTrue(DomSanitizer.verifiesSelectorPolicy(html, DEFAULT.trustedSelectors()));
        assertFalse(DomSanitizer.verifiesSelectorPolicy(html, Set.of("known")));
        assertFalse(DomSanitizer.verifiesSelectorPolicy("<body><input id=\"not/an/id\"></body>", DEFAULT.trustedSelectors()));
        assertEquals(java.util.List.of(
                new DomSanitizer.SelectorToken("input", "id", "new-form", DomSanitizer.SelectorKind.TRUSTED_LITERAL),
                new DomSanitizer.SelectorToken("input", "class", "known", DomSanitizer.SelectorKind.TRUSTED_LITERAL),
                new DomSanitizer.SelectorToken("input", "class", alias, DomSanitizer.SelectorKind.SANITIZED_ALIAS)),
                DomSanitizer.selectorTokens(html, true));
        var unknown = DomSanitizer.selectorTokens(html, false);
        assertEquals(3, unknown.size());
        assertTrue(unknown.stream().allMatch(token -> token.provenance() == DomSanitizer.SelectorKind.UNKNOWN));
        assertTrue(DomSanitizer.selectorTokens(html.substring(0, html.indexOf(alias)), true).isEmpty(),
                "An incomplete, paginated tag must not reveal any selector tokens");
    }

    @Test void trustedLiteralsSurviveReceiptCapAfterManyEarlyAliases() {
        var projection = new StringBuilder(BODY);
        for (int i = 0; i < 32; i++) {
            String hex = Integer.toHexString(i);
            projection.append("\n1\tdiv\t\tngwi-alias-").append("0".repeat(32 - hex.length())).append(hex).append("\t");
        }
        projection.append("\n1\tinput\tnew-form\t\t");
        String html = DomSanitizer.render(projection.toString(), DEFAULT);
        var tokens = DomSanitizer.selectorTokens(html, true);

        assertEquals(24, tokens.size());
        assertEquals("new-form", tokens.get(0).token());
        assertEquals(DomSanitizer.SelectorKind.TRUSTED_LITERAL, tokens.get(0).provenance());
    }

    @Test void keepsNavigationAndCaptureOrderAfterLocatorDetailIsTruncated() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY, () -> 0);
        collector.enableTimeline();
        collector.telemetry(BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN, 0,
                EvidenceKind.NAVIGATION_STARTED, null);
        for (int i = 0; i < 1000; i++) {
            collector.telemetry(BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN, 1,
                    EvidenceKind.MATCH_COUNT, 1);
        }
        var login = collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, 1,
                budget -> Optional.of(FORM));
        collector.telemetry(BankOperation.LOGIN, PageRole.ACCOUNTS, FrameRole.MAIN, 2,
                EvidenceKind.DOCUMENT_CHANGED, null);
        login.complete(Outcome.SUCCESS);
        collector.capture(BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS, Outcome.FAILURE, 3,
                budget -> { throw new IllegalArgumentException("synthetic-private-evidence"); });
        var trace = collector.trace(RunEvidence.FailureKind.BANK_SCRIPT, java.util.List.of());
        assertTrue(trace.truncated());
        assertEquals(12, trace.events().size());
        assertEquals(EvidenceKind.CAPTURED, trace.events().get(9).kind());
        assertEquals(collector.snapshots().getFirst().observedAt(), trace.events().get(9).at());
        assertEquals(2, trace.events().get(10).document());
        assertEquals(EvidenceKind.CAPTURE_UNAVAILABLE, trace.events().get(11).kind());
        assertFalse(trace.toString().contains("synthetic-private-evidence"));
    }

    @Test void capsTotalEventsAndRejectsUnsafeValues() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        collector.enableTimeline();
        for (int i = 0; i < RunEvidence.MAX_EVENTS + 1; i++) {
            collector.telemetry(BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.CHILD, i,
                    EvidenceKind.DOCUMENT_CHANGED, null);
        }
        var trace = collector.trace(null, java.util.List.of());
        assertTrue(trace.truncated());
        assertEquals(RunEvidence.MAX_EVENTS, trace.events().size());
        var time = trace.events().getFirst().at();
        assertThrows(IllegalArgumentException.class, () -> new RunEvidence.Event(0, time, BankOperation.LOGIN,
                PageRole.LOGIN_FORM, FrameRole.MAIN, 1, EvidenceKind.MATCH_COUNT, 10001));
        assertThrows(IllegalArgumentException.class, () -> new RunEvidence.Trace(
                java.util.List.of(trace.events().getLast(), trace.events().getFirst()), false, false, null, java.util.List.of()));
    }

    @Test void hashesCanonicalStructureAndAttachesAnOutcomeOnce() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        var first = collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM,
                budget -> Optional.of(FORM + "\n2\tinput\t\tknown new-form\t"));
        assertTrue(collector.snapshots().isEmpty());
        first.complete(Outcome.SUCCESS);
        first.complete(Outcome.FAILURE);
        observe(collector, FORM + "\n2\tinput\t\tnew-form known\t");
        observe(collector, FORM + "\n1\tinput\t\tnew-form known\t");
        var snapshots = collector.snapshots();
        assertEquals(3, snapshots.size());
        assertEquals(RUN, snapshots.getFirst().run());
        assertEquals(Outcome.SUCCESS, snapshots.getFirst().outcome());
        assertEquals("<body><form id=\"new-form\"><input class=\"known new-form\"></form></body>",
                snapshots.getFirst().sanitizedHtml());
        assertEquals(snapshots.get(0).structuralSha256(), snapshots.get(1).structuralSha256());
        assertNotEquals(snapshots.get(0).structuralSha256(), snapshots.get(2).structuralSha256());
        assertTrue(snapshots.getFirst().structuralSha256().matches("[a-f0-9]{64}"));
        assertFalse(snapshots.getFirst().toString().contains("new-form"));
    }

    @Test void discardsUntrustedLiteralsMalformedStructureAndOversizeEvidence() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        for (String input : new String[]{FORM.replace("new-form", "unverified"), FORM + "\n3\tp\t\t\t",
                FORM + "\n1\tscript\t\t\t", FORM + "\n0\tbody\t\t\t", FORM + "x".repeat(65536),
                FORM.replace("new-form", "\" onclick=\"secret")}) {
            observe(collector, input);
        }
        assertTrue(collector.snapshots().isEmpty());
        String alias = "ngwi-alias-" + "f".repeat(32);
        observe(collector, FORM.replace("new-form", alias));
        assertTrue(collector.snapshots().getFirst().sanitizedHtml().contains(alias));
    }

    @Test void skipsWithoutHeadroomAndRejectsLateOrFailedCapture() {
        var remaining = new AtomicLong(Duration.ofMillis(125).toNanos());
        var now = new AtomicLong();
        var observedBudget = new java.util.concurrent.atomic.AtomicReference<Duration>();
        var unexpectedReads = new AtomicLong();
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, remaining::get, now::get);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); })
                .complete(Outcome.FAILURE);
        remaining.set(PLENTY);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            observedBudget.set(budget);
            now.addAndGet(budget.toNanos());
            return Optional.of(FORM);
        }).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            throw new IllegalStateException("browser diagnostic");
        }).complete(Outcome.FAILURE);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            throw new NoClassDefFoundError("optional capture source");
        }).complete(Outcome.FAILURE);
        collector.capture(BankOperation.LOGIN, PageRole.ACCOUNTS, budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); })
                .complete(Outcome.FAILURE);
        assertTrue(collector.snapshots().isEmpty());
        assertTrue(BankOperationObserver.DISABLED.policy().isEmpty());
        assertEquals(Duration.ofMillis(100), observedBudget.get());
        assertEquals(0, unexpectedReads.get());
    }

    @Test void storageVerificationUsesTheSameCanonicalProjectionWithoutAnAliasKey() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        observe(collector, FORM);
        var snapshot = collector.snapshots().getFirst();
        assertEquals(snapshot, HtmlSnapshotCollector.verifyForStorage(RUN, snapshot.observedAt(), BankOperation.LOGIN,
                PageRole.LOGIN_FORM, Outcome.FAILURE, FORM, snapshot.structuralSha256(), Set.of("new-form")).orElseThrow());
        assertTrue(HtmlSnapshotCollector.verifyForStorage(RUN, snapshot.observedAt(), BankOperation.LOGIN,
                PageRole.LOGIN_FORM, Outcome.FAILURE, FORM, snapshot.structuralSha256(), Set.of()).isEmpty());
        String invalidLiteral = "\"onload=\"data";
        assertNull(DomSanitizer.render(FORM.replace("new-form", invalidLiteral), Set.of(invalidLiteral), 10, 4, 1024));
    }

    @Test void enforcesAggregateBudgetEvenWhenTheFirstCaptureIsStillPending() {
        var policy = new Policy(Duration.ofMillis(100), Duration.ZERO, 8, 4, 48, 48,
                DEFAULT.trustedSelectors(), DEFAULT.aliasKey());
        var collector = new HtmlSnapshotCollector(RUN, policy, () -> PLENTY);
        var first = collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> Optional.of(FORM));
        observe(collector, FORM);
        first.complete(Outcome.SUCCESS);
        assertEquals(1, collector.snapshots().size());
    }

    @Test void keepsKeyPrivateAndDoesNotInterpretConfiguredLiteralsAsTemplatePlaceholders() {
        byte[] key = new byte[32];
        var policy = Policy.defaults(Set.of("__KEY__", "__MAX_BYTES__"), key);
        key[0] = 1;
        policy.aliasKey()[0] = 2;
        assertEquals(0, policy.aliasKey()[0]);
        assertFalse(policy.toString().contains("aliasKey"));
        var source = DomSanitizer.selectorSource(policy);
        assertTrue(source.contains("new Set([\"__KEY__\",\"__MAX_BYTES__\"])"));
    }

    @Test void skipsUnselectedAndDuplicateSuccessBeforeReadingAndEvictsSuccessForFailure() {
        var policy = new Policy(Duration.ofMillis(100), Duration.ZERO, 8, 4, 48, 48,
                DEFAULT.trustedSelectors(), DEFAULT.aliasKey());
        var unexpectedReads = new AtomicLong();
        var collector = new HtmlSnapshotCollector(RUN, policy, () -> PLENTY, Set.of(BankOperation.LOGIN));
        collector.capture(BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.SUCCESS,
                budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); }).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                budget -> Optional.of(FORM)).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); }).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.FAILURE,
                budget -> Optional.of(BODY + "\n1\tmain\tknown\t\t")).complete(Outcome.FAILURE);
        assertEquals(1, collector.snapshots().size());
        assertEquals(Outcome.FAILURE, collector.snapshots().getFirst().outcome());
        assertEquals(PageRole.ACCOUNTS, collector.snapshots().getFirst().pageRole());
        assertEquals(0, unexpectedReads.get());
    }

    @Test void reportsAbsentReservationAndPerRunLimitWhileFailureStillCaptures() {
        var unexpectedReads = new AtomicLong();
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY, Set.of(BankOperation.LOGIN));
        collector.enableTimeline();
        collector.capture(BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS, Outcome.SUCCESS, 1,
                budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); });
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, 2,
                budget -> Optional.of(FORM)).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, 3,
                budget -> { unexpectedReads.incrementAndGet(); return Optional.empty(); });
        collector.capture(BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS, Outcome.FAILURE, 4,
                budget -> Optional.of(BODY)).complete(Outcome.FAILURE);

        var trace = collector.trace(null, java.util.List.of());
        assertEquals(java.util.List.of(EvidenceKind.CAPTURE_NOT_RESERVED, EvidenceKind.CAPTURED,
                EvidenceKind.CAPTURE_ALREADY_RETAINED, EvidenceKind.CAPTURED),
                trace.events().stream().map(RunEvidence.Event::kind).toList());
        assertEquals(Outcome.FAILURE, collector.snapshots().getLast().outcome());
        assertEquals(0, unexpectedReads.get());
    }

    @Test void rejectsForgedCaptureMarkersAndOffThreadCallbacks() throws Exception {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        collector.enableTimeline();
        collector.telemetry(BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN, 1,
                EvidenceKind.CAPTURED, null);
        var pending = collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, 2,
                budget -> Optional.of(FORM));
        var thread = Thread.ofPlatform().start(() -> {
            collector.telemetry(BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN, 2,
                    EvidenceKind.NAVIGATION_STARTED, null);
            pending.complete(Outcome.FAILURE);
        });
        thread.join();
        assertTrue(collector.snapshots().isEmpty());
        assertEquals(1, collector.trace(null, java.util.List.of()).events().size());
        assertEquals(EvidenceKind.CAPTURE_PENDING, collector.trace(null, java.util.List.of()).events().getFirst().kind());
        pending.complete(Outcome.SUCCESS);
        assertEquals(Outcome.SUCCESS, collector.snapshots().getFirst().outcome());
    }

    @Test void recordsAssertionFromOptionalCaptureWithoutPropagatingIt() {
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, () -> PLENTY);
        collector.enableTimeline();
        var evidence = collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM,
                budget -> { throw new AssertionError("synthetic-private-evidence"); });
        assertSame(BankOperationObserver.Pending.NONE, evidence);
        var trace = collector.trace(null, java.util.List.of());
        assertEquals(EvidenceKind.CAPTURE_UNAVAILABLE, trace.events().getFirst().kind());
        assertFalse(trace.toString().contains("synthetic-private-evidence"));
    }

    private static void observe(HtmlSnapshotCollector collector, String projection) {
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> Optional.of(projection))
                .complete(Outcome.FAILURE);
    }
}
