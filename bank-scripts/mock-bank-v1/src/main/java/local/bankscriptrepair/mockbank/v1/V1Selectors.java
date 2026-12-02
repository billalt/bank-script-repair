package local.bankscriptrepair.mockbank.v1;

final class V1Selectors {
    static final String HTML_REFRESH = "meta[http-equiv=refresh i]";

    static final String LOGIN_FORM = "#loginForm";
    static final String USERNAME = "#username";
    static final String PASSWORD = "#password";
    static final String LOGIN_BUTTON = "#loginBtn";

    static final String ACCOUNTS_LIST = "#accountsList";
    static final String ACCOUNTS_LIST_CHILD = ":scope > *";
    static final String ACCOUNT_ITEM = ".account-item";
    static final String ACCOUNT_LIST_ROW = ":scope > li" + ACCOUNT_ITEM;
    static final String ACCOUNT_NUMBER = ".account-number";
    static final String ACCOUNT_TYPE = ".account-type";
    static final String ACCOUNT_BALANCE = ".account-balance";
    static final String ACCOUNT_CURRENCY = ".account-currency";
    static final String TRANSACTIONS_LINK = ".transactions-link";
    static final String TOTAL_BALANCE = "#totalBalance";

    static final String TRANSACTIONS_TABLE = "#transactionsTable";
    static final String TRANSACTIONS_TABLE_ELEMENT = "table" + TRANSACTIONS_TABLE;
    static final String TRANSACTIONS_BODY = ":scope > tbody";
    static final String TRANSACTIONS_BODY_CHILD = ":scope > *";
    static final String TRANSACTIONS_ACCOUNT_NUMBER = "#accountNumber";
    static final String TRANSACTION_ROW = ".transaction-row";
    static final String TRANSACTION_BODY_ROW = ":scope > tr" + TRANSACTION_ROW;
    static final String TRANSACTION_ID = ".transaction-id";
    static final String TRANSACTION_DATE = ".transaction-date";
    static final String TRANSACTION_DESCRIPTION = ".transaction-description";
    static final String TRANSACTION_AMOUNT = ".transaction-amount";
    static final String TRANSACTION_TYPE = ".transaction-type";
    static final String TRANSACTION_CURRENCY = ".transaction-currency";

    private V1Selectors() {
    }
}
