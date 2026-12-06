package local.bankscriptrepair.hintsdk;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;

/** Normalization of verified, canonical sanitizer output. Never use this as an HTML sanitizer. */
public final class DomNormalization {
    public static final int VERSION = 1;
    private static final int MAX_NODES = 10_000;
    private static final int MAX_DEPTH = 64;
    private static final Set<String> CONTROLS = Set.of("form", "button", "input", "select", "option", "textarea");
    private static final Pattern TAG = Pattern.compile("<(/?)([a-z][a-z0-9]*)(?: id=\"([A-Za-z0-9_-]+)\")?"
            + "(?: class=\"([A-Za-z0-9_ -]++)\")?(?: name=\"([A-Za-z0-9_-]+)\")?>");
    private static final Pattern TAG_NAME = Pattern.compile("[a-z][a-z0-9]{0,31}");
    private static final Pattern SELECTOR = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");

    /** One collection shape. Optional container and cell tags are empty when unused. */
    public record Policy(String anchorTag, String anchorId, String containerTag,
                         String itemTag, String itemClass, String cellTag) {
        public Policy {
            if (!tag(anchorTag) || !SELECTOR.matcher(anchorId).matches()
                    || !(containerTag.isEmpty() || tag(containerTag)) || !tag(itemTag)
                    || !SELECTOR.matcher(itemClass).matches() || !(cellTag.isEmpty() || tag(cellTag))) {
                throw new IllegalArgumentException("Invalid DOM normalization policy");
            }
        }

        private static boolean tag(String value) {
            return TAG_NAME.matcher(value).matches() && !CONTROLS.contains(value)
                    && !value.equals("br") && !value.equals("body") && DomSanitizer.supportsTag(value);
        }
    }

    public enum Status { KNOWN, UNSUPPORTED, ANCHOR_MISSING, AMBIGUOUS, LIMIT }

    public record Result(int version, Status status, String sha256) {
        public Result {
            if (version != VERSION || status == null || ((status == Status.KNOWN) != (sha256 != null))
                    || (sha256 != null && !sha256.matches("[a-f0-9]{64}"))) {
                throw new IllegalArgumentException("Invalid DOM normalization result");
            }
        }
    }

    private DomNormalization() {}

    public static Result normalize(String html, PageRole role, Policy policy) {
        if (html.length() > HtmlSnapshotCollector.MAX_STORED_HTML_BYTES) return unknown(Status.LIMIT);
        if (policy == null || role == PageRole.LOGIN_FORM) return unknown(Status.UNSUPPORTED);
        var parsed = parse(html, policy);
        if (parsed.failure != null) return unknown(parsed.failure);
        Node anchor = parsed.anchor;
        if (anchor == null) return unknown(parsed.reviewedRows ? Status.ANCHOR_MISSING : Status.UNSUPPORTED);
        if (!anchor.tag.equals(policy.anchorTag())) return unknown(Status.AMBIGUOUS);
        Node list = anchor;
        if (!policy.containerTag().isEmpty()) {
            var candidates = anchor.children.stream().filter(n -> n.tag.equals(policy.containerTag())).toList();
            if (candidates.size() != 1) return unknown(Status.AMBIGUOUS);
            list = candidates.getFirst();
        }

        // An empty collection provides no observable item schema.
        if (list.children.isEmpty()) return unknown(Status.AMBIGUOUS);
        Node first = list.children.getFirst();
        String template = html.substring(first.start, first.end);
        for (Node node : list.children) {
            if (!node.tag.equals(policy.itemTag()) || !node.hasClass(policy.itemClass())
                    || !node.matches(html, template) || node.unsafeRepeat()
                    || (!policy.cellTag().isEmpty() && (node.children.isEmpty()
                        || node.children.stream().anyMatch(cell -> !cell.tag.equals(policy.cellTag()))))) {
                return unknown(Status.AMBIGUOUS);
            }
        }
        // The marker cannot occur in canonical HTML. Only multiplicity is removed.
        var canonical = "ngwi-dom-normalization-v1\n" + role.name() + "\n" + html.substring(0, list.inner)
                + "\n#reviewed-repeat\n" + template + "\n" + html.substring(list.close);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.US_ASCII));
            return new Result(VERSION, Status.KNOWN, HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static Result unknown(Status status) { return new Result(VERSION, status, null); }

    private static Parsed parse(String html, Policy policy) {
        var stack = new ArrayDeque<Node>();
        var tag = TAG.matcher(html);
        Node anchor = null;
        int at = 0;
        int nodes = 0;
        boolean reviewedRows = false;
        while (at < html.length()) {
            tag.region(at, html.length());
            if (!tag.lookingAt()) return new Parsed(null, false, Status.AMBIGUOUS);
            String name = tag.group(2);
            if (!tag.group(1).isEmpty()) {
                if (stack.isEmpty() || !stack.peek().tag.equals(name) || tag.end() - at != name.length() + 3) {
                    return new Parsed(null, false, Status.AMBIGUOUS);
                }
                var node = stack.pop();
                node.close = at;
                node.end = tag.end();
                if (stack.isEmpty() && node.end != html.length()) return new Parsed(null, false, Status.AMBIGUOUS);
            } else {
                if (++nodes > MAX_NODES || stack.size() > MAX_DEPTH) return new Parsed(null, false, Status.LIMIT);
                if (stack.isEmpty() != name.equals("body") || (stack.isEmpty() && at != 0)) {
                    return new Parsed(null, false, Status.AMBIGUOUS);
                }
                var node = new Node(name, tag.group(3), tag.group(4), tag.group(5), at, tag.end());
                if (name.equals(policy.itemTag()) && node.hasClass(policy.itemClass())) reviewedRows = true;
                if (policy.anchorId().equals(tag.group(3))) {
                    if (anchor != null) return new Parsed(null, false, Status.AMBIGUOUS);
                    anchor = node;
                }
                if (!stack.isEmpty()) stack.peek().children.add(node);
                if (name.equals("br") || name.equals("input")) {
                    node.close = node.inner;
                    node.end = node.inner;
                } else {
                    stack.push(node);
                }
            }
            at = tag.end();
        }
        if (!stack.isEmpty() || nodes == 0) return new Parsed(null, false, Status.AMBIGUOUS);
        return new Parsed(anchor, reviewedRows, null);
    }

    private record Parsed(Node anchor, boolean reviewedRows, Status failure) {}

    private static final class Node {
        final String tag;
        final String id;
        final String classes;
        final String name;
        final int start;
        final int inner;
        final List<Node> children = new ArrayList<>();
        int close;
        int end;

        Node(String tag, String id, String classes, String name, int start, int inner) {
            this.tag = tag;
            this.id = id;
            this.classes = classes;
            this.name = name;
            this.start = start;
            this.inner = inner;
        }

        boolean hasClass(String expected) {
            return classes != null && (" " + classes + " ").contains(" " + expected + " ");
        }

        boolean unsafeRepeat() {
            if (id != null || name != null || CONTROLS.contains(tag)) return true;
            for (Node child : children) {
                if (child.unsafeRepeat()) return true;
            }
            return false;
        }

        boolean matches(String html, String template) {
            return end - start == template.length() && html.regionMatches(start, template, 0, template.length());
        }
    }
}
