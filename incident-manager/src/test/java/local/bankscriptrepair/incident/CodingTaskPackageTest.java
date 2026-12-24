package local.bankscriptrepair.incident;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static local.bankscriptrepair.incident.InvestigationContract.*;
import static org.junit.jupiter.api.Assertions.*;

class CodingTaskPackageTest {
    private static final List<String> SOURCE = """
            class Fixture {
                static final String TABLE = "#transactionsTable";
                static final String ELEMENT = "table" + TABLE;

                void first() {}

                void second() {}
            }
            """.lines().toList();
    private static final String DIGEST = "a".repeat(64);
    private static final InvestigationEvidence.Entry FILE = new InvestigationEvidence.Entry("f1",
            "bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/mockbank/v1/Fixture.java",
            DIGEST, 200, false, true, "b".repeat(40));

    @Test void archivedSpecificationWithoutNegativeContractsRetainsItsDigestInput() {
        var specification = new CodingTaskPackage.Specification("GET_TRANSACTIONS", "SELECTOR_MISMATCH",
                List.of(), List.of(), List.of(), List.of(), null);
        var archived = new CodingTaskPackage(null, 3, null, null, null, null, null, 1,
                null, null, "", "READY", List.of(), specification, List.of(), List.of(), List.of(),
                List.of(), List.of(), false, null, List.of(), null, List.of(), null);
        var json = FailureEvent.JSON.writeValueAsString(archived);
        assertFalse(FailureEvent.JSON.readTree(json).path("repairSpecification").has("negativeContracts"));
        assertEquals(json, FailureEvent.JSON.writeValueAsString(CodingTaskPackage.decode(json)));
    }

    @Test void verifiedAdjacentFieldsSupplyBothDeclarations() throws Exception {
        var cite = citation(2, 3);
        var selection = select(cite, true, receipt("OK", DIGEST, "f1", 2, 3));
        assertEquals(List.of("TABLE", "ELEMENT"), selection.declarations().stream().map(JavaSourceUnits.Unit::name).toList());
        assertNull(selection.edit());
    }

    @Test void spanningMethodsDoesNotGrantEditsEvenInTheRepairPlan() throws Exception {
        var cite = citation(5, 7);
        var receipt = receipt("OK", DIGEST, "f1", 5, 7);
        var selection = select(cite, true, receipt);
        assertEquals(List.of("first", "second"), selection.declarations().stream().map(JavaSourceUnits.Unit::name).toList());
        assertNull(selection.edit());
        assertNull(select(citation(5, 5), false, receipt).edit());
        assertEquals(new CodingTaskPackage.EditRange("f1", 5, 5, DIGEST),
                select(citation(5, 5), true, receipt).edit());
    }

    @Test void requiresOneSuccessfulReceiptForTheEntireRangeAndPinnedDigest() throws Exception {
        var cite = citation(2, 3);
        assertNull(select(cite, true, receipt("OK", DIGEST, "f1", 2, 2), receipt("OK", DIGEST, "f1", 3, 3)));
        assertNull(select(cite, true, receipt("OK", "c".repeat(64), "f1", 2, 3)));
        assertNull(select(cite, true, receipt("OK", DIGEST, "f2", 2, 3)));
        assertNull(select(cite, true, receipt("MISSING", DIGEST, "f1", 2, 3)));
    }

    @Test void rejectsSourceOutsideDeclarationsAndNonblankGaps() throws Exception {
        assertNull(select(citation(1, 3), false, receipt("OK", DIGEST, "f1", 1, 3)));
        assertNull(select(citation(5, 8), false, receipt("OK", DIGEST, "f1", 5, 8)));
        var lines = new java.util.ArrayList<>(SOURCE);
        lines.set(5, "    static {}");
        assertNull(CodingTaskPackage.citationUnits(citation(5, 7), FILE,
                List.of(receipt("OK", DIGEST, "f1", 5, 7)), lines,
                JavaSourceUnits.parse(String.join("\n", lines)), true));
    }

    private static CodingTaskPackage.CitationUnits select(SourceCitation cite, boolean planned, Turn... receipts)
            throws Exception {
        return CodingTaskPackage.citationUnits(cite, FILE, List.of(receipts), SOURCE,
                JavaSourceUnits.parse(String.join("\n", SOURCE)), planned);
    }

    private static SourceCitation citation(int first, int last) {
        return new SourceCitation("c4", "f1", first, last);
    }

    private static Turn receipt(String status, String digest, String file, int first, int last) {
        return new Turn(null, 0, null, new Receipt("c4", status,
                FailureEvent.JSON.valueToTree(Map.of("file", Map.of("digest", digest))),
                List.of(new SourceRange(file, first, last))));
    }
}
