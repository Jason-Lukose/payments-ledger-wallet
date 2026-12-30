package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;

/**
 * Raw SQL that bypasses the Java services. Entries are posted without touching balances, because
 * these tests are about which rows PostgreSQL accepts. The database is shared with other tests, so
 * each test creates its own accounts and rows.
 */
abstract class RawSqlTestBase extends PostgresTestBase {

  static final String APP = "ledger_app";
  static final String OWNER = "ledger_owner";

  static final String PERMISSION_DENIED = "42501";
  static final String NOT_NULL_VIOLATION = "23502";
  static final String FOREIGN_KEY_VIOLATION = "23503";
  static final String UNIQUE_VIOLATION = "23505";
  static final String CHECK_VIOLATION = "23514";
  static final String APPEND_ONLY = "LG003";
  static final String HOLD_CHANGE = "LG006";
  static final String HOLD_EXPIRY = "LG007";
  static final String WRONG_ENTRY_TYPE = "LG008";
  static final String REFUNDED_TOO_MUCH = "LG009";
  static final String REFUNDED_AND_REVERSED = "LG010";
  static final String NOT_REVERSIBLE = "LG011";
  static final String WRONG_ISOLATION = "LG012";

  UUID alice;
  UUID bob;

  @BeforeEach
  void createAccounts() throws SQLException {
    alice = createCustomer(UUID.randomUUID(), "USD");
    bob = createCustomer(UUID.randomUUID(), "USD");
  }

  static void assertState(String sqlState, ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(sqlState));
  }

  /** For CHECK violations, where the state alone does not say which rule refused the row. */
  static void assertConstraint(String constraint, ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(
            SQLException.class,
            e -> {
              assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION);
              assertThat(e.getMessage()).contains('"' + constraint + '"');
            });
  }

  /** A new connection with an open transaction. Closing it without commit rolls back. */
  static Connection begin(String role) throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), role, APP.equals(role) ? APP_PASSWORD : OWNER_PASSWORD);
    connection.setAutoCommit(false);
    return connection;
  }

  static void execute(Connection tx, String sql, Object... params) throws SQLException {
    try (PreparedStatement statement = tx.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setObject(i + 1, params[i]);
      }
      statement.execute();
    }
  }

  static String query(Connection tx, String sql, Object... params) throws SQLException {
    try (PreparedStatement statement = tx.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getString(1);
      }
    }
  }

  /** The first column of the first row, as committed. */
  static String committed(String sql, Object... params) throws SQLException {
    try (Connection tx = begin(OWNER)) {
      return query(tx, sql, params);
    }
  }

  static UUID createCustomer(UUID owner, String currency) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection tx = begin(APP)) {
      insertCustomer(tx, id, owner, currency);
      tx.commit();
    }
    return id;
  }

  static void insertCustomer(Connection tx, UUID id, UUID owner, String currency)
      throws SQLException {
    execute(
        tx,
        "INSERT INTO accounts (id, owner_id, kind, currency) VALUES (?, ?, 'CUSTOMER', ?)",
        id,
        owner,
        currency);
    execute(tx, "INSERT INTO account_balances (account_id, currency) VALUES (?, ?)", id, currency);
  }

  static UUID systemAccount(String code) throws SQLException {
    return UUID.fromString(
        committed("SELECT id FROM accounts WHERE code = ? AND currency = 'USD'", code));
  }

  /** A balanced entry that moves an amount between two accounts. Returns its id. */
  static UUID insertEntry(
      Connection tx, String type, UUID reverses, UUID from, UUID to, long amount)
      throws SQLException {
    UUID entry = UUID.randomUUID();
    execute(
        tx,
        "INSERT INTO journal_entries (id, type, currency, reverses_entry_id)"
            + " VALUES (?, ?, 'USD', ?)",
        entry,
        type,
        reverses);
    execute(
        tx,
        "INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)"
            + " VALUES (?, ?, 'DEBIT', ?, 'USD'), (?, ?, 'CREDIT', ?, 'USD')",
        entry,
        from,
        amount,
        entry,
        to,
        amount);
    return entry;
  }

  interface Work {
    void run(Connection tx) throws SQLException;
  }

  /**
   * Runs two transactions on two connections that overlap for certain: the second starts once the
   * first has done its work but not committed, and the first commits once PostgreSQL reports that
   * the second is waiting for it. If nothing makes the second wait, it finishes while the first is
   * still open, which is the overlap that a missing lock would allow.
   *
   * @return the SQLSTATE that stopped the second transaction, or "COMMITTED"
   */
  static String secondOutcome(Work first, Work second) throws Exception {
    try (Connection one = begin(APP);
        Connection two = begin(APP);
        Connection observer = begin(OWNER);
        ExecutorService thread = Executors.newSingleThreadExecutor()) {
      int onePid = Integer.parseInt(query(one, "SELECT pg_backend_pid()"));
      int twoPid = Integer.parseInt(query(two, "SELECT pg_backend_pid()"));
      first.run(one);
      Future<String> outcome =
          thread.submit(() -> {
            try {
              second.run(two);
              two.commit();
              return "COMMITTED";
            } catch (SQLException e) {
              two.rollback();
              return e.getSQLState();
            }
          });
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (!outcome.isDone()
          && !"t".equals(query(observer, "SELECT ? = ANY (pg_blocking_pids(?))", onePid, twoPid))) {
        if (System.nanoTime() > deadline) {
          // Ends the second transaction's wait, so that the thread can finish.
          one.rollback();
          throw new AssertionError("the second transaction neither finished nor waited");
        }
        Thread.onSpinWait();
      }
      one.commit();
      return outcome.get(30, TimeUnit.SECONDS);
    }
  }
}
