package local.bankscriptrepair.bankscript.api;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.Objects;

public record AccountSnapshot(
        String accountId,
        String accountNumber,
        String accountType,
        BigDecimal balance,
        Currency currency,
        List<Transaction> transactions) {

    public AccountSnapshot {
        Validation.requireText(accountId, "accountId");
        Validation.requireText(accountNumber, "accountNumber");
        Validation.requireText(accountType, "accountType");
        Objects.requireNonNull(balance, "balance");
        Objects.requireNonNull(currency, "currency");
        transactions = List.copyOf(Objects.requireNonNull(transactions, "transactions"));
    }
}
