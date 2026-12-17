package local.bankscriptrepair.hintsdk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;

/** Builds the isolated selector and validates its ASCII structural projection before rendering HTML. */
public final class DomSanitizer {
    private static final Set<String> TAGS = Set.of("body", "main", "section", "article", "aside", "header", "footer",
            "div", "p", "form", "label", "input", "button", "a", "ul", "ol", "li", "table", "thead", "tbody",
            "tfoot", "tr", "th", "td", "dl", "dt", "dd", "h1", "h2", "h3", "strong", "span", "time", "select",
            "option", "textarea", "fieldset", "legend", "nav", "br");
    private static final Set<String> VOID = Set.of("input", "br");
    private static final List<String> ATTRIBUTES = List.of("id", "class", "name");
    private static final Pattern ALIAS = Pattern.compile("ngwi-alias-[a-f0-9]{32}");
    private static final Pattern LITERAL = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");
    public static final String SELECTOR_POLICY_HEADER = "Snapshot-Selector-Policy";
    public static final String SELECTOR_POLICY_V1 = "ngwi-dom-sanitizer-v1";
    private static final Pattern SELECTOR_ATTRIBUTE = Pattern.compile(" (id|class|name)=\"([^\"]*)\"");
    private static final Pattern OPEN_TAG = Pattern.compile("<([a-z]+)(?: (?:id|class|name)=\"[A-Za-z0-9_ -]+\")*>");
    private static final int MAX_RECEIPT_SELECTORS = 24;
    private static final Pattern DEPTH = Pattern.compile("0|[1-9][0-9]?");

    private DomSanitizer() {}

    static boolean supportsTag(String tag) { return TAGS.contains(tag); }

    /** Pass this source only to a single, isolated selector engine and keep it out of logs. */
    public static String selectorSource(Policy policy) {
        try (var source = DomSanitizer.class.getResourceAsStream("dom-selector.js")) {
            if (source == null) {
                throw new IllegalStateException("Snapshot selector is unavailable");
            }
            return new String(source.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__TAGS__", literals(TAGS))
                    .replace("__KEY__", HexFormat.of().formatHex(policy.aliasKey()))
                    .replace("__MAX_NODES__", Integer.toString(policy.maxNodes()))
                    .replace("__MAX_DEPTH__", Integer.toString(policy.maxDepth()))
                    .replace("__MAX_BYTES__", Integer.toString(policy.maxSnapshotBytes()))
                    .replace("__TRUSTED__", literals(policy.trustedSelectors()));
        } catch (IOException failure) {
            throw new IllegalStateException("Snapshot selector is unavailable");
        }
    }

    private static String literals(Set<String> tokens) {
        return tokens.stream().sorted().map(token -> "\"" + token + "\"").collect(Collectors.joining(",", "[", "]"));
    }

    static String render(String projection, Policy policy) {
        return render(projection, policy.trustedSelectors(), policy.maxNodes(), policy.maxDepth(), policy.maxSnapshotBytes());
    }

    static String render(String projection, Set<String> trustedSelectors, int maxNodes, int maxDepth, int maxBytes) {
        if (projection.isEmpty() || projection.length() > maxBytes) {
            return null;
        }
        var html = new StringBuilder();
        var stack = new ArrayList<String>();
        var rows = projection.split("\n", -1);
        if (rows.length > maxNodes) {
            return null;
        }
        for (String row : rows) {
            String[] fields = row.split("\t", -1);
            if (fields.length != 5 || !DEPTH.matcher(fields[0]).matches() || !TAGS.contains(fields[1])) {
                return null;
            }
            int depth = Integer.parseInt(fields[0]);
            if (depth > maxDepth || depth > stack.size()
                    || (depth == 0) != (stack.isEmpty()) || (depth == 0) != fields[1].equals("body")
                    || (depth > 0 && VOID.contains(stack.get(depth - 1)))) {
                return null;
            }
            while (stack.size() > depth) {
                close(html, stack.removeLast());
            }
            html.append('<').append(fields[1]);
            for (int i = 0; i < ATTRIBUTES.size(); i++) {
                if (!writeAttribute(html, ATTRIBUTES.get(i), fields[i + 2], trustedSelectors)) {
                    return null;
                }
            }
            html.append('>');
            stack.add(fields[1]);
            if (html.length() > maxBytes) {
                return null;
            }
        }
        while (!stack.isEmpty()) {
            close(html, stack.removeLast());
        }
        return html.length() <= maxBytes ? html.toString() : null;
    }

    /**
     * Recheck the selector policy on stored canonical output before advertising it on the read API.
     * Stored HTML has already passed render during ingestion. A changed allowlist can only withdraw trust.
     */
    public static boolean verifiesSelectorPolicy(String sanitizedHtml, Set<String> trustedSelectors) {
        var attrs = SELECTOR_ATTRIBUTE.matcher(sanitizedHtml);
        while (attrs.find()) {
            for (String token : attrs.group(2).split(" ", -1)) {
                if (!allowedToken(token, trustedSelectors)) return false;
            }
        }
        return true;
    }

    public enum SelectorKind { TRUSTED_LITERAL, SANITIZED_ALIAS, UNKNOWN }
    public record SelectorToken(String tag, String attribute, String token, SelectorKind provenance) {}

    /** Describe only complete, already-visible attributes within a verified ASCII HTML excerpt. */
    public static List<SelectorToken> selectorTokens(String htmlExcerpt, boolean verifiedPolicy) {
        var tokens = new LinkedHashSet<SelectorToken>();
        var tags = OPEN_TAG.matcher(htmlExcerpt);
        while (tags.find()) {
            if (!TAGS.contains(tags.group(1))) continue;
            var attrs = SELECTOR_ATTRIBUTE.matcher(tags.group());
            while (attrs.find()) {
                for (String token : attrs.group(2).split(" ", -1)) {
                    SelectorKind kind = SelectorKind.UNKNOWN;
                    if (verifiedPolicy) {
                        if (ALIAS.matcher(token).matches()) kind = SelectorKind.SANITIZED_ALIAS;
                        else if (LITERAL.matcher(token).matches() && !token.startsWith("ngwi-alias-"))
                            kind = SelectorKind.TRUSTED_LITERAL;
                    }
                    tokens.add(new SelectorToken(tags.group(1), attrs.group(1), token, kind));
                }
            }
        }
        // The receipt limit is small by design. Keep trusted executable
        // literals visible even when early page chrome contains many aliases;
        // stable sorting preserves DOM order within each provenance class.
        return tokens.stream().sorted(Comparator.comparingInt(token -> switch (token.provenance()) {
            case TRUSTED_LITERAL -> 0;
            case SANITIZED_ALIAS -> 1;
            case UNKNOWN -> 2;
        })).limit(MAX_RECEIPT_SELECTORS).toList();
    }

    private static boolean allowedToken(String token, Set<String> trustedSelectors) {
        return ALIAS.matcher(token).matches() || (trustedSelectors.contains(token) && LITERAL.matcher(token).matches()
                && !token.startsWith("ngwi-alias-"));
    }

    private static boolean writeAttribute(StringBuilder html, String attribute, String value, Set<String> trustedSelectors) {
        if (value.isEmpty()) {
            return true;
        }
        var ordered = new TreeSet<String>();
        String[] tokens = value.split(" ", -1);
        if (!attribute.equals("class") && tokens.length != 1) {
            return false;
        }
        for (String token : tokens) {
            if (!allowedToken(token, trustedSelectors)) {
                return false;
            }
            ordered.add(token);
        }
        html.append(' ').append(attribute).append("=\"").append(String.join(" ", ordered)).append('"');
        return true;
    }

    private static void close(StringBuilder output, String tag) {
        if (!VOID.contains(tag)) {
            output.append("</").append(tag).append('>');
        }
    }
}
