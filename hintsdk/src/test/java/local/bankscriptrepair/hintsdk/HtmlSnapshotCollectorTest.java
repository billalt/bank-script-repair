package local.bankscriptrepair.hintsdk;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver;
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
        var collector = new HtmlSnapshotCollector(RUN, DEFAULT, remaining::get, now::get);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> fail("capture started without headroom"))
                .complete(Outcome.FAILURE);
        remaining.set(PLENTY);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            assertEquals(Duration.ofMillis(100), budget);
            now.addAndGet(budget.toNanos());
            return Optional.of(FORM);
        }).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            throw new IllegalStateException("browser diagnostic");
        }).complete(Outcome.FAILURE);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> {
            throw new NoClassDefFoundError("optional capture source");
        }).complete(Outcome.FAILURE);
        collector.capture(BankOperation.LOGIN, PageRole.ACCOUNTS, budget -> fail("capture used the wrong page role"))
                .complete(Outcome.FAILURE);
        assertTrue(collector.snapshots().isEmpty());
        assertTrue(BankOperationObserver.DISABLED.policy().isEmpty());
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
        var collector = new HtmlSnapshotCollector(RUN, policy, () -> PLENTY, Set.of(BankOperation.LOGIN));
        collector.capture(BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.SUCCESS,
                budget -> fail("unsampled source was read")).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                budget -> Optional.of(FORM)).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                budget -> fail("duplicate source was read")).complete(Outcome.SUCCESS);
        collector.capture(BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.FAILURE,
                budget -> Optional.of(BODY + "\n1\tmain\tknown\t\t")).complete(Outcome.FAILURE);
        assertEquals(1, collector.snapshots().size());
        assertEquals(Outcome.FAILURE, collector.snapshots().getFirst().outcome());
        assertEquals(PageRole.ACCOUNTS, collector.snapshots().getFirst().pageRole());
    }

    private static void observe(HtmlSnapshotCollector collector, String projection) {
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> Optional.of(projection))
                .complete(Outcome.FAILURE);
    }
}
