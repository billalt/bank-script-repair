package local.bankscriptrepair.bankscript.api;

import java.util.Objects;

final class Validation {
    private Validation() {
    }

    static void requireText(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
