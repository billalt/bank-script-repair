package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import local.bankscriptrepair.hintsdk.DomSanitizer;

/** Conservative evidence of a selector-only substitution on a reviewed synthetic fixture. */
final class ParserCompatibility {
    record Fixture(int version, String profileDigest, List<Variant> variants) {}
    record Variant(String tag, String oldId, String newId, String shapeDigest) {}
    record Proof(int version, String kind, String oldId, String newId, String baselineCapture,
                 String currentCapture, String fixtureProofDigest, String shapeDigest) {}

    private static final Pattern LITERAL = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");
    private static final Pattern ATTRIBUTES = Pattern.compile(" (id|class|name)=\"([A-Za-z0-9_ -]+)\"");

    private ParserCompatibility() {}

    static Variant verify(SnapshotEvidenceClient.VerifiedSnapshot baseline, SnapshotEvidenceClient.VerifiedSnapshot current,
                          Fixture fixture, String profileDigest) {
        if (baseline == null || current == null || !baseline.verifiedSelectorPolicy() || !current.verifiedSelectorPolicy()
                || fixture == null || fixture.version() != 1 || !FailureEvent.hash(profileDigest)
                || !profileDigest.equals(fixture.profileDigest()) || fixture.variants() == null
                || fixture.variants().size() > 8) return null;
        String before = new String(baseline.html(), StandardCharsets.US_ASCII);
        String after = new String(current.html(), StandardCharsets.US_ASCII);
        String shape = shapeDigest(before);
        var variants = fixture.variants().stream().filter(variant -> shape.equals(variant.shapeDigest())
                && sameWithIdSubstitution(before, after, variant)).toList();
        return variants.size() == 1 ? variants.getFirst() : null;
    }

    static String shapeDigest(String html) {
        var tokens = new java.util.HashMap<String, Integer>();
        var attributes = ATTRIBUTES.matcher(html);
        var normalized = new StringBuilder();
        while (attributes.find()) {
            var ids = java.util.Arrays.stream(attributes.group(2).split(" "))
                    .map(value -> tokens.computeIfAbsent(value, ignored -> tokens.size()).toString()).toList();
            attributes.appendReplacement(normalized, " " + attributes.group(1) + "=\"" + String.join(" ", ids) + "\"");
        }
        attributes.appendTail(normalized);
        return FailureEvent.digest(normalized.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean sameWithIdSubstitution(String before, String after, Variant variant) {
        if (variant.oldId() == null || variant.newId() == null || variant.oldId().equals(variant.newId())
                || !LITERAL.matcher(variant.oldId()).matches() || !LITERAL.matcher(variant.newId()).matches()
                || variant.oldId().startsWith("ngwi-alias-") || variant.newId().startsWith("ngwi-alias-")) return false;
        String oldAttribute = " id=\"" + variant.oldId() + "\"";
        String newAttribute = " id=\"" + variant.newId() + "\"";
        if (occurrences(before, oldAttribute) != 1 || occurrences(after, newAttribute) != 1
                || before.contains(newAttribute) || after.contains(oldAttribute)
                || !after.replace(newAttribute, oldAttribute).equals(before)) return false;
        return hasTrustedId(before, variant.tag(), variant.oldId()) && hasTrustedId(after, variant.tag(), variant.newId());
    }

    private static int occurrences(String html, String attribute) {
        return (html.length() - html.replace(attribute, "").length()) / attribute.length();
    }

    private static boolean hasTrustedId(String html, String tag, String id) {
        return DomSanitizer.selectorTokens(html, true).stream().anyMatch(token ->
                token.tag().equals(tag) && token.attribute().equals("id") && token.token().equals(id)
                        && token.provenance() == DomSanitizer.SelectorKind.TRUSTED_LITERAL);
    }
}
