package local.bankscriptrepair.bankscript.api;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.Objects;

public record BankSnapshot(BigDecimal totalBalance, Currency currency, List<AccountSnapshot> accounts) {
    public BankSnapshot {
        Objects.requireNonNull(totalBalance, "totalBalance");
        Objects.requireNonNull(currency, "currency");
        accounts = List.copyOf(Objects.requireNonNull(accounts, "accounts"));
    }
}
