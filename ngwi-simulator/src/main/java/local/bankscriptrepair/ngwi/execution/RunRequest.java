package local.bankscriptrepair.ngwi.execution;

import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record RunRequest(String bankId, String scriptVersion) {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    public RunRequest {
        requireIdentifier(bankId, "bankId");
        if (scriptVersion != null) {
            requireIdentifier(scriptVersion, "scriptVersion");
        }
    }

    static void requireIdentifier(String value, String field) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }
}
