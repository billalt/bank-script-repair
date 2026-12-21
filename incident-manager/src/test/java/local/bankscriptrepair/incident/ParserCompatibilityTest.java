package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ParserCompatibilityTest {
    private static final String PROFILE = "a".repeat(64);
    private static final String BEFORE = "<body><ul id=\"old-panel\"><li class=\"ngwi-alias-"
            + "1".repeat(32) + "\"><span></span><a></a></li></ul></body>";
    private static final String AFTER = BEFORE.replace("old-panel", "new-panel");
    private static final ParserCompatibility.Variant VARIANT = new ParserCompatibility.Variant(
            "ul", "old-panel", "new-panel", ParserCompatibility.shapeDigest(BEFORE));
    private static final ParserCompatibility.Fixture FIXTURE = new ParserCompatibility.Fixture(1, PROFILE, List.of(VARIANT));

    @Test
    void acceptsOnlyTheSingleTrustedIdSubstitutionBoundToTheReviewedFixture() {
        assertEquals(VARIANT, ParserCompatibility.verify(snapshot(BEFORE, true), snapshot(AFTER, true), FIXTURE, PROFILE));
        assertNull(ParserCompatibility.verify(snapshot(BEFORE, true), snapshot(AFTER, true), FIXTURE, "b".repeat(64)));
        assertNull(ParserCompatibility.verify(snapshot(BEFORE, true), snapshot(AFTER, false), FIXTURE, PROFILE));
        assertNull(ParserCompatibility.verify(snapshot(BEFORE, true), null, FIXTURE, PROFILE));
        assertNull(ParserCompatibility.verify(snapshot(BEFORE, true), snapshot(AFTER, true), null, PROFILE));
    }

    @Test
    void rejectsMissingRowsDuplicateContainersAndChangedSelectorRelationships() {
        for (String incompatible : List.of(
                AFTER.replace("<span></span>", ""), AFTER.replace("</ul>", "</ul><ul id=\"new-panel\"></ul>"),
                AFTER.replace("<a></a>", "<button></button>"), AFTER.replace("1".repeat(32), "2".repeat(32)))) {
            assertNull(ParserCompatibility.verify(snapshot(BEFORE, true), snapshot(incompatible, true), FIXTURE, PROFILE));
        }
    }

    private static SnapshotEvidenceClient.VerifiedSnapshot snapshot(String html, boolean trusted) {
        return new SnapshotEvidenceClient.VerifiedSnapshot(html.getBytes(StandardCharsets.US_ASCII), trusted);
    }
}
