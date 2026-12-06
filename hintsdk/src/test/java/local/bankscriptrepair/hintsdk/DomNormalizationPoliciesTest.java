package local.bankscriptrepair.hintsdk;

import java.util.Locale;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

import static local.bankscriptrepair.hintsdk.DomNormalization.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class DomNormalizationPoliciesTest {
    private static final String DIGEST = "a".repeat(64);
    private static final String TRANSACTIONS = "<body><ol id=\"history\"><li class=\"entry\"><span></span></li></ol></body>";

    @Test void selectsReviewedPoliciesByBankArtifactAndRoleAtFleetScale() {
        var config = new StringBuilder();
        for (int i = 0; i < 15_000; i++) {
            String scope = "bank-" + String.format(Locale.ROOT, "%05d", i) + "\tv1\t" + DIGEST;
            config.append(scope).append("\tTRANSACTIONS\tol\thistory\t\tli\tentry\t\n");
            config.append(scope).append("\tACCOUNTS\tsection\tportfolio\t\tarticle\tcard\t\n");
        }
        var policies = DomNormalizationPolicies.parse(config.toString());
        var last = run("bank-14999", DIGEST);
        var success = policies.normalize(TRANSACTIONS, last, PageRole.TRANSACTIONS);
        assertEquals(KNOWN, success.status());
        assertEquals(success, policies.normalize(TRANSACTIONS.replace("</ol>",
                "<li class=\"entry\"><span></span></li></ol>"), last, PageRole.TRANSACTIONS));
        assertEquals(KNOWN, policies.normalize("<body><section id=\"portfolio\"><article class=\"card\"></article>"
                + "</section></body>", last, PageRole.ACCOUNTS).status());
        assertEquals(UNSUPPORTED, policies.normalize(TRANSACTIONS, run("bank-14999", "b".repeat(64)),
                PageRole.TRANSACTIONS).status());
        assertEquals(UNSUPPORTED, policies.normalize(TRANSACTIONS, run("bank-15000", DIGEST),
                PageRole.TRANSACTIONS).status());
    }

    @Test void rejectsDuplicateAndUnsafePoliciesAndDefaultsToUnsupported() {
        String valid = "bank\tv1\t" + DIGEST + "\tTRANSACTIONS\tol\thistory\t\tli\tentry\t\n";
        assertThrows(IllegalArgumentException.class, () -> DomNormalizationPolicies.parse(valid + valid));
        assertThrows(IllegalArgumentException.class, () -> DomNormalizationPolicies.parse(valid.replace("history", "a > b")));
        assertThrows(IllegalArgumentException.class, () -> DomNormalizationPolicies.parse(valid.replace("\tli\t", "\tinput\t")));
        assertEquals(UNSUPPORTED, DomNormalizationPolicies.load("").normalize(TRANSACTIONS, run("bank", DIGEST),
                PageRole.TRANSACTIONS).status());
    }

    private static RunIdentity run(String bank, String digest) {
        return new RunIdentity(UUID.randomUUID(), bank, "v1", "r1", digest);
    }
}
