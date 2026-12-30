package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Raw SQL that bypasses the Java services, to prove PostgreSQL refuses to break the ledger rules.
 * The database is shared with other tests, so each test creates its own accounts and rows.
 */
class LedgerConstraintsIT extends PostgresTestBase {

  private static final String APP = "ledger_app";
  private static final String OWNER = "ledger_owner";

  private static final String PERMISSION_DENIED = "42501";
  private static final String CHECK_VIOLATION = "23514";
  private static final String FOREIGN_KEY_VIOLATION = "23503";
  private static final String UNIQUE_VIOLATION = "23505";
  private static final String UNBALANCED = "LG001";
  private static final String LATE_POSTING = "LG002";
  private static final String APPEND_ONLY = "LG003";
  private static final String IDEMPOTENCY_CHANGE = "LG004";
  private static final String MISSING_RESULT = "LG005";

  private UUID alice;
  private UUID bob;

  @BeforeEach
  void createAccounts() throws SQLException {
    alice = createCustomer("USD");
    bob = createCustomer("USD");
  }

  @Test
  void aValidTransferIsAccepted() throws SQLException {
    UUID entry = UUID.randomUUID();
    String key = UUID.randomUUID().toString();
    try (Connection tx = begin(APP)) {
      // Fund alice first, as a deposit would.
      UUID deposit = UUID.randomUUID();
      UUID funding = testFunding(tx);
      insertEntry(tx, deposit, "DEPOSIT", "USD", null);
      insertPosting(tx, deposit, funding, "DEBIT", 500, "USD");
      insertPosting(tx, deposit, alice, "CREDIT", 500, "USD");
      addToBalance(tx, funding, -500);
      addToBalance(tx, alice, 500);

      insertKey(tx, alice, key);
      execute(
          tx,
          "SELECT 1 FROM account_balances WHERE account_id IN (?, ?) ORDER BY account_id"
              + " FOR UPDATE",
          alice,
          bob);
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", 200, "USD");
      insertPosting(tx, entry, bob, "CREDIT", 200, "USD");
      addToBalance(tx, alice, -200);
      addToBalance(tx, bob, 200);
      insertTransfer(tx, alice, bob, entry);
      setResult(tx, alice, key);
      tx.commit();
    }

    assertThat(count("SELECT balance_minor FROM account_balances WHERE account_id = ?", alice))
        .isEqualTo(300);
    assertThat(count("SELECT balance_minor FROM account_balances WHERE account_id = ?", bob))
        .isEqualTo(200);
    assertThat(count("SELECT count(*) FROM postings WHERE entry_id = ?", entry)).isEqualTo(2);
  }

  @Test
  void anUnbalancedEntryIsRejectedAtCommit() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", 100, "USD");
      insertPosting(tx, entry, bob, "CREDIT", 99, "USD");

      assertState(UNBALANCED, tx::commit);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void anEntryWithNoPostingsIsRejectedAtCommit(String role) throws SQLException {
    try (Connection tx = begin(role)) {
      insertEntry(tx, UUID.randomUUID(), "TRANSFER", "USD", null);

      assertState(UNBALANCED, tx::commit);
    }
  }

  @Test
  void anEntryWithOnePostingIsRejectedAtCommit() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", 100, "USD");

      assertState(UNBALANCED, tx::commit);
    }
  }

  @Test
  void checkingConstraintsEarlyDoesNotAllowAnUnbalancedPostingAfterwards() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", 100, "USD");
      insertPosting(tx, entry, bob, "CREDIT", 100, "USD");
      execute(tx, "SET CONSTRAINTS ALL IMMEDIATE");

      assertState(UNBALANCED, () -> insertPosting(tx, entry, bob, "CREDIT", 1, "USD"));
    }
  }

  @Test
  void totalsLargerThanBigintAreSummedWithoutOverflow() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", Long.MAX_VALUE, "USD");
      insertPosting(tx, entry, alice, "DEBIT", Long.MAX_VALUE, "USD");
      insertPosting(tx, entry, bob, "CREDIT", Long.MAX_VALUE, "USD");
      insertPosting(tx, entry, bob, "CREDIT", Long.MAX_VALUE, "USD");
      tx.commit();
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void aZeroOrNegativePostingIsRejected(long amount) throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);

      assertState(CHECK_VIOLATION, () -> insertPosting(tx, entry, alice, "DEBIT", amount, "USD"));
    }
  }

  @Test
  void aPostingInAnotherCurrencyThanItsEntryIsRejected() throws SQLException {
    UUID euros = createCustomer("EUR");
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);

      assertState(
          FOREIGN_KEY_VIOLATION, () -> insertPosting(tx, entry, euros, "CREDIT", 100, "EUR"));
    }
  }

  @Test
  void aPostingInAnotherCurrencyThanItsAccountIsRejected() throws SQLException {
    UUID euros = createCustomer("EUR");
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);

      assertState(
          FOREIGN_KEY_VIOLATION, () -> insertPosting(tx, entry, euros, "CREDIT", 100, "USD"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void aNegativeCustomerBalanceIsRejected(String role) throws SQLException {
    try (Connection tx = begin(role)) {
      assertState(CHECK_VIOLATION, () -> addToBalance(tx, alice, -1));
    }
  }

  @Test
  void aCustomerCannotBeAllowedToGoNegative() throws SQLException {
    try (Connection tx = begin(OWNER)) {
      assertState(
          CHECK_VIOLATION,
          () ->
              execute(
                  tx,
                  "INSERT INTO accounts (owner_id, kind, currency, allow_negative)"
                      + " VALUES (uuidv7(), 'CUSTOMER', 'USD', true)"));
    }
    try (Connection tx = begin(OWNER)) {
      // The balance row cannot claim a permission the account does not have.
      assertState(
          FOREIGN_KEY_VIOLATION,
          () ->
              execute(
                  tx,
                  "UPDATE account_balances SET allow_negative = true WHERE account_id = ?",
                  alice));
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "UPDATE accounts SET owner_id = owner_id",
        "DELETE FROM accounts",
        "TRUNCATE accounts CASCADE",
        "UPDATE journal_entries SET type = type",
        "DELETE FROM journal_entries",
        "TRUNCATE journal_entries CASCADE",
        "UPDATE postings SET amount_minor = amount_minor + 1",
        "DELETE FROM postings",
        "TRUNCATE postings",
        "UPDATE transfers SET amount_minor = amount_minor + 1",
        "DELETE FROM transfers",
        "TRUNCATE transfers CASCADE"
      })
  void postedRowsCannotBeChanged(String sql) throws SQLException {
    commitTransfer();

    try (Connection tx = begin(APP)) {
      assertState(PERMISSION_DENIED, () -> execute(tx, sql));
    }
    try (Connection tx = begin(OWNER)) {
      assertState(APPEND_ONLY, () -> execute(tx, sql));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void postingsCannotBeAddedToACommittedEntry(String role) throws SQLException {
    UUID entry = commitTransfer();

    try (Connection tx = begin(role)) {
      assertState(LATE_POSTING, () -> insertPosting(tx, entry, alice, "DEBIT", 1, "USD"));
    }
  }

  @Test
  void theOwnerCannotForgeTheCreatingTransaction() throws SQLException {
    UUID entry = UUID.randomUUID();
    try (Connection tx = begin(OWNER)) {
      execute(
          tx,
          "INSERT INTO journal_entries (id, type, currency, created_xid)"
              + " VALUES (?, 'TRANSFER', 'USD', '999999999'::xid8)",
          entry);
      insertPosting(tx, entry, alice, "DEBIT", 1, "USD");
      insertPosting(tx, entry, bob, "CREDIT", 1, "USD");
      tx.commit();
    }

    assertThat(count("SELECT created_xid::text::bigint FROM journal_entries WHERE id = ?", entry))
        .isNotEqualTo(999999999);
  }

  @Test
  void anEntryCanBeReversedOnlyOnce() throws SQLException {
    UUID original = commitTransfer();
    try (Connection tx = begin(APP)) {
      reverse(tx, original);
      tx.commit();
    }

    try (Connection tx = begin(APP)) {
      assertState(UNIQUE_VIOLATION, () -> reverse(tx, original));
    }
  }

  @Test
  void onlyAReversalNamesAReversedEntry() throws SQLException {
    UUID original = commitTransfer();
    try (Connection tx = begin(APP)) {
      assertState(
          CHECK_VIOLATION, () -> insertEntry(tx, UUID.randomUUID(), "TRANSFER", "USD", original));
    }
    try (Connection tx = begin(APP)) {
      assertState(
          CHECK_VIOLATION, () -> insertEntry(tx, UUID.randomUUID(), "REVERSAL", "USD", null));
    }
  }

  @Test
  void aTransferToTheSameAccountIsRejected() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = UUID.randomUUID();
      insertEntry(tx, entry, "TRANSFER", "USD", null);

      assertState(CHECK_VIOLATION, () -> insertTransfer(tx, alice, alice, entry));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void anIdempotencyResultCannotBeRewritten(String role) throws SQLException {
    String key = commitKey();

    try (Connection tx = begin(role)) {
      assertState(IDEMPOTENCY_CHANGE, () -> setResult(tx, alice, key));
    }
    try (Connection tx = begin(role)) {
      assertState(
          IDEMPOTENCY_CHANGE,
          () ->
              execute(
                  tx, "UPDATE idempotency_keys SET result = NULL WHERE idempotency_key = ?", key));
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "UPDATE idempotency_keys SET operation = 'OTHER'",
        "DELETE FROM idempotency_keys",
        "TRUNCATE idempotency_keys"
      })
  void idempotencyRecordsCannotBeChangedOrRemoved(String sql) throws SQLException {
    commitKey();

    try (Connection tx = begin(APP)) {
      assertState(PERMISSION_DENIED, () -> execute(tx, sql));
    }
    try (Connection tx = begin(OWNER)) {
      assertState(IDEMPOTENCY_CHANGE, () -> execute(tx, sql));
    }
  }

  @Test
  void settingTheResultCannotChangeAnythingElse() throws SQLException {
    try (Connection tx = begin(OWNER)) {
      String key = UUID.randomUUID().toString();
      insertKey(tx, alice, key);

      assertState(
          IDEMPOTENCY_CHANGE,
          () ->
              execute(
                  tx,
                  "UPDATE idempotency_keys SET result = '{}', request_hash = sha256('other')"
                      + " WHERE idempotency_key = ?",
                  key));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void aKeyWithoutAResultCannotBeCommitted(String role) throws SQLException {
    try (Connection tx = begin(role)) {
      insertKey(tx, alice, UUID.randomUUID().toString());

      assertState(MISSING_RESULT, tx::commit);
    }
  }

  @Test
  void theSameKeyCannotBeStoredTwice() throws SQLException {
    String key = commitKey();

    try (Connection tx = begin(APP)) {
      assertState(UNIQUE_VIOLATION, () -> insertKey(tx, alice, key));
    }
  }

  private static void assertState(String sqlState, ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(sqlState));
  }

  /** A new connection with an open transaction. Closing it without commit rolls back. */
  private static Connection begin(String role) throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), role, APP.equals(role) ? APP_PASSWORD : OWNER_PASSWORD);
    connection.setAutoCommit(false);
    return connection;
  }

  private static void execute(Connection tx, String sql, Object... params) throws SQLException {
    try (PreparedStatement statement = tx.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setObject(i + 1, params[i]);
      }
      statement.execute();
    }
  }

  private static long count(String sql, Object param) throws SQLException {
    try (Connection tx = begin(OWNER);
        PreparedStatement statement = tx.prepareStatement(sql)) {
      statement.setObject(1, param);
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  private static UUID createCustomer(String currency) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection tx = begin(APP)) {
      execute(
          tx,
          "INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?, ?, 'CUSTOMER', ?)",
          id,
          UUID.randomUUID(),
          currency);
      execute(
          tx, "INSERT INTO account_balances (account_id, currency) VALUES (?, ?)", id, currency);
      tx.commit();
    }
    return id;
  }

  private static UUID testFunding(Connection tx) throws SQLException {
    try (Statement statement = tx.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")) {
      rows.next();
      return rows.getObject(1, UUID.class);
    }
  }

  private static void insertEntry(
      Connection tx, UUID id, String type, String currency, UUID reverses) throws SQLException {
    execute(
        tx,
        "INSERT INTO journal_entries (id, type, currency, reverses_entry_id) VALUES (?, ?, ?, ?)",
        id,
        type,
        currency,
        reverses);
  }

  private static void insertPosting(
      Connection tx, UUID entry, UUID account, String direction, long amount, String currency)
      throws SQLException {
    execute(
        tx,
        "INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)"
            + " VALUES (?, ?, ?, ?, ?)",
        entry,
        account,
        direction,
        amount,
        currency);
  }

  private static void addToBalance(Connection tx, UUID account, long delta) throws SQLException {
    execute(
        tx,
        "UPDATE account_balances SET balance_minor = balance_minor + ?, updated_at = now()"
            + " WHERE account_id = ?",
        delta,
        account);
  }

  private static void insertTransfer(Connection tx, UUID from, UUID to, UUID entry)
      throws SQLException {
    execute(
        tx,
        "INSERT INTO transfers"
            + " (from_account_id, to_account_id, amount_minor, currency, status, entry_id)"
            + " VALUES (?, ?, 200, 'USD', 'COMPLETED', ?)",
        from,
        to,
        entry);
  }

  private static void insertKey(Connection tx, UUID caller, String key) throws SQLException {
    execute(
        tx,
        "INSERT INTO idempotency_keys (caller_id, idempotency_key, operation, request_hash)"
            + " VALUES (?, ?, 'TRANSFER', sha256('request'))",
        caller,
        key);
  }

  private static void setResult(Connection tx, UUID caller, String key) throws SQLException {
    execute(
        tx,
        "UPDATE idempotency_keys SET result = '{\"status\":\"COMPLETED\"}'"
            + " WHERE caller_id = ? AND idempotency_key = ?",
        caller,
        key);
  }

  private String commitKey() throws SQLException {
    String key = UUID.randomUUID().toString();
    try (Connection tx = begin(APP)) {
      insertKey(tx, alice, key);
      setResult(tx, alice, key);
      tx.commit();
    }
    return key;
  }

  /** Commits an entry and its transfer row, without touching balances. */
  private UUID commitTransfer() throws SQLException {
    UUID entry = UUID.randomUUID();
    try (Connection tx = begin(APP)) {
      insertEntry(tx, entry, "TRANSFER", "USD", null);
      insertPosting(tx, entry, alice, "DEBIT", 200, "USD");
      insertPosting(tx, entry, bob, "CREDIT", 200, "USD");
      insertTransfer(tx, alice, bob, entry);
      tx.commit();
    }
    return entry;
  }

  private void reverse(Connection tx, UUID original) throws SQLException {
    UUID reversal = UUID.randomUUID();
    insertEntry(tx, reversal, "REVERSAL", "USD", original);
    insertPosting(tx, reversal, bob, "DEBIT", 200, "USD");
    insertPosting(tx, reversal, alice, "CREDIT", 200, "USD");
  }
}
