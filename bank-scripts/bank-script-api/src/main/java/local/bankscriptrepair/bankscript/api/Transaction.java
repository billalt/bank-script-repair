package local.bankscriptrepair.bankscript.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Objects;

public record Transaction(
        String transactionId,
        String accountId,
        LocalDate date,
        String description,
        BigDecimal amount,
        Currency currency,
        TransactionType type) {

    public Transaction {
        Validation.requireText(transactionId, "transactionId");
        Validation.requireText(accountId, "accountId");
        Objects.requireNonNull(date, "date");
        Validation.requireText(description, "description");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(type, "type");
    }
}
