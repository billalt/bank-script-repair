package local.bankscriptrepair.mockbank.v1;

import java.util.ArrayList;
import java.util.List;

import local.bankscriptrepair.bankscript.api.AccountSnapshot;
import local.bankscriptrepair.bankscript.api.BankOperationObserver;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankSnapshot;

public final class MockBankV1Script implements BankScript {
    @Override
    public BankSnapshot run(BankScriptConfig config) throws BankScriptException {
        return run(config, BankOperationObserver.DISABLED);
    }

    @Override
    public BankSnapshot run(BankScriptConfig config, BankOperationObserver observer) throws BankScriptException {
        var capture = new PlaywrightSnapshotCapture(observer);
        var accountsExtractor = new MockBankV1AccountsExtractor(capture);
        var transactionsExtractor = new MockBankV1TransactionsExtractor(capture);

        AuthenticatedSession session = new MockBankV1Login(capture).login(config);
        Throwable primary = null;
        try {
            var accountsPage = accountsExtractor.extract(session, config);
            List<AccountSnapshot> accounts = new ArrayList<>(accountsPage.accounts().size());
            for (var account : accountsPage.accounts()) {
                var transactions = transactionsExtractor.extract(session, config, account);
                accounts.add(new AccountSnapshot(account.accountId(), account.accountNumber(), account.accountType(),
                        account.balance(), account.currency(), transactions));
            }
            return new BankSnapshot(accountsPage.totalBalance(), accountsPage.currency(), accounts);
        } catch (BankScriptException | RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            session.closeAfter(primary);
        }
    }
}
