package local.bankscriptrepair.hintsdk;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;

import static local.bankscriptrepair.hintsdk.DomNormalization.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class DomNormalizationTest {
    private static final DomNormalization.Policy TRANSACTIONS =
            new DomNormalization.Policy("table", "transactionsTable", "tbody", "tr", "transaction-row", "td");
    private static final DomNormalization.Policy ACCOUNTS =
            new DomNormalization.Policy("ul", "accountsList", "", "li", "account-item", "");
    private static final String ROW = "<tr class=\"transaction-row\"><td class=\"transaction-id\"></td>"
            + "<td class=\"transaction-date\"></td><td class=\"transaction-description\"></td>"
            + "<td class=\"transaction-amount\"></td><td class=\"transaction-type\"></td>"
            + "<td class=\"transaction-currency\"></td></tr>";
    private static final String HEADER = "<thead><tr><th></th><th></th><th></th>"
            + "<th class=\"amount\"></th><th></th><th></th></tr></thead>";
    private static final String ACCOUNT = "<li class=\"account-item\"><h2 class=\"account-type\"></h2>"
            + "<p class=\"number\"><span class=\"account-number\"></span></p>"
            + "<p class=\"balance\"><span class=\"account-balance\"></span><span class=\"account-currency\"></span></p>"
            + "<a class=\"transactions-link\"></a></li>";

    @Test void accountAndTransactionMultiplicityDisappearsWhenRowsProvideTheSchema() {
        var transactions = DomNormalization.normalize(transactions(ROW), PageRole.TRANSACTIONS, TRANSACTIONS);
        var accounts = DomNormalization.normalize(accounts(ACCOUNT), PageRole.ACCOUNTS, ACCOUNTS);
        assertEquals(KNOWN, transactions.status());
        assertEquals(KNOWN, accounts.status());
        assertNotEquals(transactions.sha256(), accounts.sha256());
        for (int count : new int[] {2, 30}) {
            assertEquals(transactions, DomNormalization.normalize(transactions(ROW.repeat(count)), PageRole.TRANSACTIONS, TRANSACTIONS));
            assertEquals(accounts, DomNormalization.normalize(accounts(ACCOUNT.repeat(count)), PageRole.ACCOUNTS, ACCOUNTS));
        }
    }

    @Test void preservesSelectorsHierarchyElementKindsAndOrderedColumnShapes() {
        String standard = transactions(ROW);
        var original = DomNormalization.normalize(standard, PageRole.TRANSACTIONS, TRANSACTIONS);
        for (String variation : new String[] {
                standard.replace("transaction-date", "activity-date"),
                standard.replace("<td class=\"transaction-id\"></td>", ""),
                standard.replace("<td class=\"transaction-id\"></td><td class=\"transaction-date\"></td>",
                        "<td class=\"transaction-date\"></td><td class=\"transaction-id\"></td>"),
                standard.replace("<td class=\"transaction-id\"></td>", "<td class=\"transaction-id\"><span></span></td>"),
                standard.replace("<table", "<section><table").replace("</table>", "</table></section>")
        }) {
            var changed = DomNormalization.normalize(variation, PageRole.TRANSACTIONS, TRANSACTIONS);
            assertEquals(KNOWN, changed.status());
            assertNotEquals(original.sha256(), changed.sha256());
        }
        assertNotEquals(DomNormalization.normalize(accounts(ACCOUNT), PageRole.ACCOUNTS, ACCOUNTS),
                DomNormalization.normalize(accounts(ACCOUNT.replace("<h2", "<h3").replace("</h2>", "</h3>")), PageRole.ACCOUNTS, ACCOUNTS));
    }

    @Test void doesNotDiscardMixedRowsAmbiguousEmptyListsOrUnreviewedRepeats() {
        assertEquals(AMBIGUOUS, DomNormalization.normalize(
                transactions(ROW + ROW.replace("transaction-date", "activity-date")), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize(transactions(""), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize(accounts(""), PageRole.ACCOUNTS, ACCOUNTS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize("<body><ul id=\"accountsList\"></ul></body>", PageRole.ACCOUNTS, ACCOUNTS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize(
                transactions(ROW).replace("</tbody>", "</tbody><tbody></tbody>"), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize(
                transactions(ROW.repeat(2)).replace("<tr class=", "<tr id=\"row-id\" class="), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(AMBIGUOUS, DomNormalization.normalize(
                transactions(ROW.replace("</td>", "<input></td>")), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(ANCHOR_MISSING, DomNormalization.normalize(
                transactions(ROW).replace("transactionsTable", "renamedTable"), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(UNSUPPORTED, DomNormalization.normalize(
                "<body><ol><li></li><li></li></ol></body>", PageRole.TRANSACTIONS, TRANSACTIONS).status());
    }

    @Test void boundsEvidenceAndRejectsTextOrNonCanonicalAttributes() {
        assertEquals(LIMIT, DomNormalization.normalize(transactions(ROW.repeat(1000)), PageRole.TRANSACTIONS, TRANSACTIONS).status());
        assertEquals(LIMIT, DomNormalization.normalize("<body>" + "<p></p>".repeat(10_000) + "</body>", PageRole.ACCOUNTS, ACCOUNTS).status());
        assertEquals(LIMIT, DomNormalization.normalize("<body>" + "<div>".repeat(65) + "</div>".repeat(65)
                + "</body>", PageRole.ACCOUNTS, ACCOUNTS).status());
        assertNull(DomNormalization.normalize(accounts(ACCOUNT.replace("<h2", "<h2 title=\"test-value\"")),
                PageRole.ACCOUNTS, ACCOUNTS).sha256());
        assertNull(DomNormalization.normalize(accounts(ACCOUNT.replace("</h2>", "test-value</h2>")), PageRole.ACCOUNTS, ACCOUNTS).sha256());
    }

    private static String transactions(String rows) {
        return "<body><table id=\"transactionsTable\">" + HEADER + "<tbody>" + rows + "</tbody></table></body>";
    }

    private static String accounts(String rows) {
        return "<body><strong id=\"totalBalance\"></strong><ul id=\"accountsList\">" + rows + "</ul></body>";
    }
}
