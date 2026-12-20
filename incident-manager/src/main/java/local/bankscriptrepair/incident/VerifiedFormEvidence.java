package local.bankscriptrepair.incident;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import local.bankscriptrepair.hintsdk.DomSanitizer;

/** Structural evidence from canonical sanitized HTML and explicitly authorized, pinned synthetic templates. */
final class VerifiedFormEvidence {
    private static final Pattern FORM_START = Pattern.compile("<form(?=\\s|>)([^<>]*)>");
    private static final Pattern TAG = Pattern.compile("<(/?)([a-z][a-z0-9-]*)([^<>]*)>");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\s([a-z][a-z-]*)=[\"']([^\"']*)[\"']");
    private static final Pattern CONTROL_OVERRIDE = Pattern.compile("\\b(?:form|formaction|formmethod)\\s*=");
    private static final Set<String> CONTROL_TAGS = Set.of("input", "button", "select", "textarea");
    private static final Set<String> TYPES = Set.of("text", "password", "email", "number", "tel", "search",
            "checkbox", "radio", "submit", "button", "reset", "hidden");

    record Control(String tag, String type, String trustedId) {}
    record Form(String trustedId, List<Control> controls, String method, String action,
                String templatePath, String templateDigest, String provenance) {}
    record Template(String path, String digest, String markup) {}

    static List<Form> describe(String sanitized, boolean verifiedPolicy, List<Template> templates) {
        var forms = new ArrayList<Form>();
        var selectors = DomSanitizer.selectorTokens(sanitized, verifiedPolicy);
        var capturedForms = forms(sanitized);
        var trustedIds = capturedForms.stream().map(form -> trustedId("form", attributes(form.attributes()), selectors)).toList();
        for (int i = 0; i < capturedForms.size(); i++) {
            var captured = capturedForms.get(i);
            String formId = trustedIds.get(i);
            if (formId != null && java.util.Collections.frequency(trustedIds, formId) != 1) formId = null;
            var controls = controls(captured.body(), selectors, false);
            var matches = new ArrayList<Form>();
            var capturedShape = shape(captured.body());
            if (formId != null && capturedShape.size() <= 128) for (var template : templates) {
                for (var fixture : forms(template.markup())) {
                    var attributes = attributes(fixture.attributes());
                    if (!formId.equals(attributes.get("id")) || !capturedShape.equals(shape(fixture.body()))) continue;
                    if (TAG.matcher(fixture.body()).results().anyMatch(tag -> CONTROL_TAGS.contains(tag.group(2))
                            && CONTROL_OVERRIDE.matcher(tag.group(3)).find()))
                        continue;
                    var typed = controls(fixture.body(), List.of(), true);
                    if (typed.size() != controls.size() || typed.size() > 16) continue;
                    var projected = new ArrayList<Control>();
                    for (int control = 0; control < controls.size(); control++)
                        projected.add(new Control(controls.get(control).tag(), typed.get(control).type(),
                                controls.get(control).trustedId()));
                    String method = attributes.getOrDefault("method", "").toLowerCase(java.util.Locale.ROOT);
                    String action = attributes.getOrDefault("action", "");
                    matches.add(new Form(formId, List.copyOf(projected),
                            Set.of("get", "post").contains(method) ? method : null,
                            action.matches("/[A-Za-z0-9_/-]{0,100}") && !action.startsWith("//") ? action : null,
                            template.path(), template.digest(), "PINNED_TEMPLATE_STRUCTURE_MATCH"));
                }
            }
            forms.add(matches.size() == 1 ? matches.getFirst()
                    : new Form(formId, controls, null, null, null, null, "SANITIZED_STRUCTURE"));
        }
        return List.copyOf(forms);
    }

    static boolean sameControls(String current, String baseline) {
        var left = forms(current);
        var right = forms(baseline);
        if (left.size() != 1 || right.size() != 1) return false;
        var leftControls = controlTags(left.getFirst().body());
        var rightControls = controlTags(right.getFirst().body());
        return !leftControls.isEmpty() && leftControls.size() <= 16
                && leftControls.stream().allMatch(tag -> tag.contains(" id=") || tag.contains(" name="))
                && leftControls.equals(rightControls) && shape(left.getFirst().body()).equals(shape(right.getFirst().body()));
    }

    private static List<String> controlTags(String body) {
        return TAG.matcher(body).results().filter(tag -> tag.group(1).isEmpty() && CONTROL_TAGS.contains(tag.group(2)))
                .map(java.util.regex.MatchResult::group).limit(17).toList();
    }

    private record FormMarkup(String attributes, String body) {}

    private static List<FormMarkup> forms(String markup) {
        var result = new ArrayList<FormMarkup>();
        var start = FORM_START.matcher(markup);
        int next = 0;
        while (start.find(next)) {
            int end = markup.indexOf("</form>", start.end());
            if (end < 0 || result.size() == 8) return List.of();
            String body = markup.substring(start.end(), end);
            if (FORM_START.matcher(body).find()) return List.of();
            result.add(new FormMarkup(start.group(1), body));
            next = end + "</form>".length();
        }
        return result;
    }

    private static List<String> shape(String markup) {
        return TAG.matcher(markup).results().map(tag -> tag.group(1) + tag.group(2)).limit(129).toList();
    }

    private static List<Control> controls(String markup, List<DomSanitizer.SelectorToken> selectors, boolean fromTemplate) {
        var result = new ArrayList<Control>();
        var tags = TAG.matcher(markup);
        while (tags.find() && result.size() <= 16) {
            String tag = tags.group(2);
            if (!tags.group(1).isEmpty() || !CONTROL_TAGS.contains(tag)) continue;
            var attrs = attributes(tags.group(3));
            String type = attrs.getOrDefault("type", "");
            result.add(new Control(tag, fromTemplate && TYPES.contains(type) ? type : null,
                    trustedId(tag, attrs, selectors)));
        }
        return List.copyOf(result);
    }

    private static Map<String, String> attributes(String tags) {
        return ATTRIBUTE.matcher(tags).results().filter(a -> Set.of("id", "type", "method", "action").contains(a.group(1)))
                .collect(Collectors.toMap(a -> a.group(1), a -> a.group(2), (first, second) -> ""));
    }

    private static String trustedId(String tag, Map<String, String> attrs, List<DomSanitizer.SelectorToken> selectors) {
        String id = attrs.get("id");
        return selectors.stream().anyMatch(t -> "id".equals(t.attribute()) && tag.equals(t.tag())
                && t.provenance() == DomSanitizer.SelectorKind.TRUSTED_LITERAL && t.token().equals(id)) ? id : null;
    }
}
