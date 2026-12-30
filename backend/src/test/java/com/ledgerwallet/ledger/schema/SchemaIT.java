package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The migrations apply to an empty database, and the runtime role can only do what it must. */
class SchemaIT extends PostgresTestBase {

  private static final String PERMISSION_DENIED = "42501";

  @Test
  void allMigrationsAreApplied() throws SQLException {
    assertThat(
            query(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
        .containsExactly("1", "2", "3", "4");
    assertThat(
            query(
                """
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
                 ORDER BY table_name
                """))
        .containsExactly(
            "account_balances",
            "accounts",
            "holds",
            "idempotency_keys",
            "journal_entries",
            "postings",
            "profiles",
            "refunds",
            "transfer_fees",
            "transfers");
  }

  @Test
  void systemAccountsAreSeededWithABalanceRow() throws SQLException {
    assertThat(
            query(
                """
                SELECT a.code || ' ' || a.currency || ' ' || b.allow_negative
                  FROM accounts a JOIN account_balances b ON b.account_id = a.id
                 WHERE a.kind = 'SYSTEM'
                 ORDER BY a.code
                """))
        .containsExactly("FEE_INCOME USD false", "TEST_FUNDING USD true");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "CREATE TABLE public.intruder (id int)",
        "CREATE SCHEMA intruder",
        "ALTER TABLE postings ADD COLUMN note text",
        "ALTER TABLE postings DISABLE TRIGGER ALL",
        "ALTER TABLE account_balances DROP CONSTRAINT account_balances_not_negative",
        "DROP TABLE postings",
        "DROP TRIGGER postings_append_only ON postings",
        "DROP FUNCTION reject_change() CASCADE",
        "DELETE FROM accounts",
        "DELETE FROM account_balances",
        "DELETE FROM journal_entries",
        "DELETE FROM postings",
        "DELETE FROM transfers",
        "DELETE FROM idempotency_keys",
        "TRUNCATE accounts CASCADE",
        "TRUNCATE account_balances",
        "TRUNCATE journal_entries CASCADE",
        "TRUNCATE postings",
        "TRUNCATE transfers",
        "TRUNCATE idempotency_keys",
        "UPDATE account_balances SET allow_negative = true",
        "UPDATE account_balances SET currency = 'EUR'",
        "UPDATE idempotency_keys SET request_hash = request_hash",
        "SELECT * FROM flyway_schema_history",
        "SET session_replication_role = replica",
        "INSERT INTO accounts (kind, code, currency) VALUES ('SYSTEM', 'MINE', 'USD')",
        "INSERT INTO accounts (kind, currency, allow_negative) VALUES ('SYSTEM', 'USD', true)",
        "INSERT INTO account_balances (account_id, currency, balance_minor)"
            + " VALUES (uuidv7(), 'USD', 100)",
        "INSERT INTO journal_entries (type, currency, created_xid)"
            + " VALUES ('DEPOSIT', 'USD', '1'::xid8)",
        "INSERT INTO idempotency_keys (caller_id, idempotency_key, operation, request_hash, result)"
            + " VALUES (uuidv7(), 'k', 'TRANSFER', sha256('x'), '{}')",
        "ALTER TABLE holds DISABLE TRIGGER ALL",
        "ALTER TABLE account_balances DROP CONSTRAINT account_balances_not_overheld",
        "DROP FUNCTION lock_entry_corrections(uuid) CASCADE",
        "INSERT INTO account_balances (account_id, currency, held_minor)"
            + " VALUES (uuidv7(), 'USD', 1)",
        "DELETE FROM holds",
        "TRUNCATE holds",
        "INSERT INTO holds (status) VALUES ('CAPTURED')",
        "INSERT INTO holds (created_at) VALUES (now())",
        "UPDATE holds SET amount_minor = 1",
        "UPDATE holds SET payer_account_id = payee_account_id",
        "UPDATE holds SET payee_account_id = payer_account_id",
        "UPDATE holds SET expires_at = now()",
        "UPDATE holds SET finished_at = now()",
        "UPDATE refunds SET amount_minor = 1",
        "DELETE FROM refunds",
        "TRUNCATE refunds",
        "INSERT INTO refunds (created_at) VALUES (now())",
        "UPDATE transfer_fees SET transfer_id = transfer_id",
        "DELETE FROM transfer_fees",
        "TRUNCATE transfer_fees",
        "UPDATE profiles SET username = 'intruder'",
        "UPDATE profiles SET wallet_account_id = uuidv7()",
        "DELETE FROM profiles",
        "TRUNCATE profiles"
      })
  void runtimeRoleIsDenied(String sql) {
    assertThatThrownBy(
            () -> {
              try (Connection connection = connect("ledger_app", APP_PASSWORD);
                  Statement statement = connection.createStatement()) {
                statement.execute(sql);
              }
            })
        .isInstanceOfSatisfying(
            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(PERMISSION_DENIED));
  }

  /** A superuser could switch off every rule at once, and run programs on the database server. */
  @Test
  void neitherOfTheApplicationsRolesIsASuperuser() throws SQLException {
    assertThat(
            query(
                """
                SELECT rolname FROM pg_roles
                 WHERE rolname LIKE 'ledger%' AND NOT rolsuper AND NOT rolcreaterole
                   AND NOT rolcreatedb AND NOT rolreplication AND NOT rolbypassrls
                 ORDER BY rolname
                """))
        .containsExactly("ledger_app", "ledger_owner");
    for (String sql :
        List.of("SET session_replication_role = replica", "COPY (SELECT 1) TO PROGRAM 'true'")) {
      assertThatThrownBy(() -> query(sql))
          .isInstanceOfSatisfying(
              SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(PERMISSION_DENIED));
    }
  }

  private static Connection connect(String user, String password) throws SQLException {
    return DriverManager.getConnection(POSTGRES.getJdbcUrl(), user, password);
  }

  private static List<String> query(String sql) throws SQLException {
    try (Connection connection = connect("ledger_owner", OWNER_PASSWORD);
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      List<String> values = new ArrayList<>();
      while (rows.next()) {
        values.add(rows.getString(1));
      }
      return values;
    }
  }
}
