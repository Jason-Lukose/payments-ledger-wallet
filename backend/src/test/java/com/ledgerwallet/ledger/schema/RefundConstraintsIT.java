package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * PostgreSQL refuses to return more than was sent, by refunds, a reversal or both, even when two
 * transactions run at once and neither locked the balances. Also covers which entries can be
 * reversed, and fees.
 */
class RefundConstraintsIT extends RawSqlTestBase {

  /** A committed transfer of 200 from alice to bob. */
  private UUID transfer;

  private UUID transferEntry;

  @BeforeEach
  void commitTransfer() throws SQLException {
    transfer = UUID.randomUUID();
    try (Connection tx = begin(APP)) {
      transferEntry = insertEntry(tx, "TRANSFER", null, alice, bob, 200);
      execute(
          tx,
          "INSERT INTO transfers"
              + " (id, from_account_id, to_account_id, amount_minor, currency, status, entry_id)"
              + " VALUES (?, ?, ?, 200, 'USD', 'COMPLETED', ?)",
          transfer,
          alice,
          bob,
          transferEntry);
      tx.commit();
    }
  }

  // Refunds

  @Test
  void partialRefundsCanAddUpToExactlyTheTransfer() throws SQLException {
    commit(tx -> refund(tx, 50));
    commit(tx -> refund(tx, 149));
    commit(tx -> refund(tx, 1));

    assertThat(refundedTotal()).isEqualTo("200");
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void refundsCannotGoOneCentOverTheTransfer(String role) throws SQLException {
    commit(tx -> refund(tx, 150));

    try (Connection tx = begin(role)) {
      assertState(REFUNDED_TOO_MUCH, () -> refund(tx, 51));
    }
    try (Connection tx = begin(role)) {
      refund(tx, 50);
      assertState(REFUNDED_TOO_MUCH, () -> refund(tx, 1));
    }
  }

  @Test
  void refundsInOneStatementAreAddedUp() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID first = insertEntry(tx, "REFUND", null, bob, alice, 150);
      UUID second = insertEntry(tx, "REFUND", null, bob, alice, 51);
      assertState(
          REFUNDED_TOO_MUCH,
          () ->
              execute(
                  tx,
                  "INSERT INTO refunds (transfer_id, entry_id, amount_minor, currency)"
                      + " VALUES (?, ?, 150, 'USD'), (?, ?, 51, 'USD')",
                  transfer,
                  first,
                  transfer,
                  second));
    }
  }

  @Test
  void hugeRefundsAreAddedUpWithoutOverflow() throws SQLException {
    commit(tx -> refund(tx, 1));
    try (Connection tx = begin(APP)) {
      assertState(REFUNDED_TOO_MUCH, () -> refund(tx, Long.MAX_VALUE));
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void aRefundNeedsAPositiveAmount(long amount) throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = insertEntry(tx, "REFUND", null, bob, alice, 1);
      assertState(CHECK_VIOLATION, () -> insertRefund(tx, entry, amount));
    }
  }

  @Test
  void aRefundMustPointToARefundEntry() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = insertEntry(tx, "TRANSFER", null, bob, alice, 50);
      assertState(WRONG_ENTRY_TYPE, () -> insertRefund(tx, entry, 50));
    }
  }

  @Test
  void aRefundEntryIsCountedOnce() throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = refund(tx, 50);
      assertState(UNIQUE_VIOLATION, () -> insertRefund(tx, entry, 50));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UPDATE refunds SET amount_minor = 1",
        "DELETE FROM refunds",
        "TRUNCATE refunds",
        "UPDATE transfer_fees SET transfer_id = transfer_id",
        "DELETE FROM transfer_fees",
        "TRUNCATE transfer_fees"
      })
  void refundsAndFeesCannotBeChanged(String sql) throws SQLException {
    commit(tx -> refund(tx, 50));
    try (Connection tx = begin(APP)) {
      assertState(PERMISSION_DENIED, () -> execute(tx, sql));
    }
    try (Connection tx = begin(OWNER)) {
      assertState(APPEND_ONLY, () -> execute(tx, sql));
    }
  }

  // Refund or reversal, never both

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void aRefundedTransferCannotBeReversed(String role) throws SQLException {
    commit(tx -> refund(tx, 1));

    try (Connection tx = begin(role)) {
      assertState(REFUNDED_AND_REVERSED, () -> reverse(tx, transferEntry));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void aReversedTransferCannotBeRefunded(String role) throws SQLException {
    commit(tx -> reverse(tx, transferEntry));

    try (Connection tx = begin(role)) {
      assertState(REFUNDED_AND_REVERSED, () -> refund(tx, 1));
    }
  }

  @Test
  void aRefundCannotBeReversed() throws SQLException {
    UUID refundEntry;
    try (Connection tx = begin(APP)) {
      refundEntry = refund(tx, 50);
      tx.commit();
    }

    try (Connection tx = begin(APP)) {
      assertState(NOT_REVERSIBLE, () -> reverse(tx, refundEntry));
    }
  }

  @Test
  void aReversalCannotBeReversed() throws SQLException {
    UUID reversal;
    try (Connection tx = begin(APP)) {
      reversal = reverse(tx, transferEntry);
      tx.commit();
    }

    try (Connection tx = begin(APP)) {
      assertState(NOT_REVERSIBLE, () -> reverse(tx, reversal));
    }
  }

  // Simultaneous transactions

  @Test
  void twoSimultaneousRefundsCannotExceedTheTransfer() throws Exception {
    assertThat(secondOutcome(tx -> refund(tx, 150), tx -> refund(tx, 51)))
        .isEqualTo(REFUNDED_TOO_MUCH);
    assertThat(refundedTotal()).isEqualTo("150");
  }

  @Test
  void twoSimultaneousRefundsThatFitBothCommit() throws Exception {
    assertThat(secondOutcome(tx -> refund(tx, 150), tx -> refund(tx, 50))).isEqualTo("COMMITTED");
    assertThat(refundedTotal()).isEqualTo("200");
  }

  @Test
  void aReversalCannotCommitDuringARefund() throws Exception {
    assertThat(secondOutcome(tx -> refund(tx, 1), tx -> reverse(tx, transferEntry)))
        .isEqualTo(REFUNDED_AND_REVERSED);
    assertThat(reversals()).isEqualTo("0");
  }

  @Test
  void aRefundCannotCommitDuringAReversal() throws Exception {
    assertThat(secondOutcome(tx -> reverse(tx, transferEntry), tx -> refund(tx, 1)))
        .isEqualTo(REFUNDED_AND_REVERSED);
    assertThat(refundedTotal()).isNull();
  }

  @ParameterizedTest
  @ValueSource(ints = {Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE})
  void anOldSnapshotIsRefusedBecauseItCouldMissARefund(int isolation) throws SQLException {
    try (Connection tx = begin(APP)) {
      tx.setTransactionIsolation(isolation);
      assertState(WRONG_ISOLATION, () -> refund(tx, 1));
    }
    try (Connection tx = begin(APP)) {
      tx.setTransactionIsolation(isolation);
      assertState(WRONG_ISOLATION, () -> reverse(tx, transferEntry));
    }
  }

  // Fees

  @Test
  void aTransferHasAtMostOneFee() throws SQLException {
    UUID income = systemAccount("FEE_INCOME");
    commit(tx -> insertFee(tx, insertEntry(tx, "FEE", null, alice, income, 5)));

    try (Connection tx = begin(APP)) {
      UUID second = insertEntry(tx, "FEE", null, alice, income, 5);
      assertState(UNIQUE_VIOLATION, () -> insertFee(tx, second));
    }
  }

  @Test
  void aFeeMustPointToAFeeEntry() throws SQLException {
    assertState(WRONG_ENTRY_TYPE, () -> commit(tx -> insertFee(tx, transferEntry)));
  }

  @Test
  void feeIncomeCannotGoNegative() throws SQLException {
    UUID income = systemAccount("FEE_INCOME");
    try (Connection tx = begin(APP)) {
      assertConstraint(
          "account_balances_not_negative",
          () ->
              execute(
                  tx,
                  "UPDATE account_balances SET balance_minor = -1 WHERE account_id = ?",
                  income));
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "refunds       | transfer_id, entry_id, amount_minor, currency | ?, ?, 1, 'EUR'",
        "transfer_fees | transfer_id, entry_id, currency               | ?, ?, 'EUR'"
      })
  void aLinkUsesTheCurrencyOfItsTransfer(String table, String columns, String values)
      throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID entry = insertEntry(tx, "REFUND", null, bob, alice, 1);
      assertState(
          FOREIGN_KEY_VIOLATION,
          () ->
              execute(
                  tx,
                  "INSERT INTO %s (%s) VALUES (%s)".formatted(table, columns, values),
                  transfer,
                  entry));
    }
  }

  private static void commit(Work work) throws SQLException {
    try (Connection tx = begin(APP)) {
      work.run(tx);
      tx.commit();
    }
  }

  private UUID refund(Connection tx, long amount) throws SQLException {
    UUID entry = insertEntry(tx, "REFUND", null, bob, alice, amount);
    insertRefund(tx, entry, amount);
    return entry;
  }

  private void insertRefund(Connection tx, UUID entry, long amount) throws SQLException {
    execute(
        tx,
        "INSERT INTO refunds (transfer_id, entry_id, amount_minor, currency)"
            + " VALUES (?, ?, ?, 'USD')",
        transfer,
        entry,
        amount);
  }

  private UUID reverse(Connection tx, UUID entry) throws SQLException {
    return insertEntry(tx, "REVERSAL", entry, bob, alice, 200);
  }

  private void insertFee(Connection tx, UUID entry) throws SQLException {
    execute(
        tx,
        "INSERT INTO transfer_fees (transfer_id, entry_id, currency) VALUES (?, ?, 'USD')",
        transfer,
        entry);
  }

  private String refundedTotal() throws SQLException {
    return committed("SELECT sum(amount_minor) FROM refunds WHERE transfer_id = ?", transfer);
  }

  private String reversals() throws SQLException {
    return committed(
        "SELECT count(*) FROM journal_entries WHERE reverses_entry_id = ?", transferEntry);
  }
}
