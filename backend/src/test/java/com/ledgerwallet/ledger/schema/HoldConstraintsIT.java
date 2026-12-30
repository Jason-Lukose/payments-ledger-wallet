package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** PostgreSQL refuses to overspend held money or to finish a hold wrongly. */
class HoldConstraintsIT extends RawSqlTestBase {

  // Held balance

  @Test
  void theWholeBalanceCanBeHeld() throws SQLException {
    try (Connection tx = begin(APP)) {
      setBalance(tx, alice, 500);
      setHeld(tx, alice, 500);
      tx.commit();
    }

    assertThat(
            committed(
                "SELECT balance_minor - held_minor FROM account_balances WHERE account_id = ?",
                alice))
        .isEqualTo("0");
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void raisingHeldCannotMakeAvailableNegative(String role) throws SQLException {
    fundWithHeld(500, 200);

    try (Connection tx = begin(role)) {
      assertConstraint("account_balances_not_overheld", () -> setHeld(tx, alice, 501));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void loweringTheBalanceCannotMakeAvailableNegative(String role) throws SQLException {
    fundWithHeld(500, 200);

    try (Connection tx = begin(role)) {
      assertConstraint("account_balances_not_overheld", () -> setBalance(tx, alice, 199));
    }
  }

  @Test
  void anOverdraftIsStillReportedAsANegativeBalance() throws SQLException {
    try (Connection tx = begin(APP)) {
      assertConstraint("account_balances_not_negative", () -> setBalance(tx, alice, -1));
    }
  }

  @Test
  void heldCannotBeNegative() throws SQLException {
    try (Connection tx = begin(APP)) {
      assertConstraint("account_balances_held_not_negative", () -> setHeld(tx, alice, -1));
    }
  }

  @Test
  void anAccountThatMayGoNegativeCannotHold() throws SQLException {
    UUID funding = systemAccount("TEST_FUNDING");
    try (Connection tx = begin(APP)) {
      assertConstraint("account_balances_no_system_holds", () -> setHeld(tx, funding, 1));
    }
  }

  // Creating a hold

  @Test
  void aNewHoldIsActive() throws SQLException {
    UUID hold = commitHold(100);

    assertThat(holdState(hold)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void aHoldNeedsAPositiveAmount(long amount) throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(CHECK_VIOLATION, () -> insertHold(tx, alice, bob, amount, "USD", "7 days"));
    }
  }

  @Test
  void aHoldNeedsTwoAccounts() throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(CHECK_VIOLATION, () -> insertHold(tx, alice, alice, 100, "USD", "7 days"));
    }
  }

  @Test
  void aHoldMustExpireAfterItWasCreated() throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(CHECK_VIOLATION, () -> insertHold(tx, alice, bob, 100, "USD", "0 days"));
    }
  }

  @Test
  void bothAccountsOfAHoldUseItsCurrency() throws SQLException {
    UUID euros = createCustomer(UUID.randomUUID(), "EUR");
    try (Connection tx = begin(APP)) {
      assertState(FOREIGN_KEY_VIOLATION, () -> insertHold(tx, alice, euros, 100, "USD", "7 days"));
    }
    try (Connection tx = begin(APP)) {
      assertState(FOREIGN_KEY_VIOLATION, () -> insertHold(tx, euros, bob, 100, "USD", "7 days"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"RELEASED", "EXPIRED"})
  void aHoldCannotBeInsertedFinished(String status) throws SQLException {
    // Only the owner gets this far: ledger_app may not name the status at all (see SchemaIT).
    try (Connection tx = begin(OWNER)) {
      assertState(
          HOLD_CHANGE,
          () ->
              execute(
                  tx,
                  "INSERT INTO holds (payer_account_id, payee_account_id, amount_minor, currency,"
                      + " status, expires_at, finished_at)"
                      + " VALUES (?, ?, 100, 'USD', ?, now() + interval '7 days', now())",
                  alice,
                  bob,
                  status));
    }
  }

  // Finishing a hold

  @ParameterizedTest
  @ValueSource(longs = {1, 60, 100})
  void aHoldCanBeCapturedUpToItsAmount(long captured) throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(APP)) {
      capture(tx, hold, captured);
      tx.commit();
    }

    assertThat(holdState(hold)).isEqualTo("CAPTURED");
    assertThat(committed("SELECT finished_at IS NOT NULL FROM holds WHERE id = ?", hold))
        .isEqualTo("t");
  }

  @ParameterizedTest
  @CsvSource({APP + ",101", APP + ",0", APP + ",-1", OWNER + ",101"})
  void aCaptureOutsideTheHeldAmountIsRejected(String role, long captured) throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(role)) {
      UUID entry = insertEntry(tx, "CAPTURE", null, alice, bob, 101);
      assertConstraint("holds_captured_within_amount", () -> capture(tx, hold, captured, entry));
    }
  }

  @Test
  void aCaptureNeedsBothAnAmountAndAnEntry() throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(APP)) {
      assertConstraint("holds_capture_shape", () -> finish(tx, hold, "CAPTURED"));
    }
    try (Connection tx = begin(APP)) {
      assertConstraint("holds_capture_shape", () -> capture(tx, hold, 50, null));
    }
  }

  @Test
  void aReleasedHoldCannotNameACapture() throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(APP)) {
      assertConstraint(
          "holds_capture_shape",
          () ->
              execute(
                  tx,
                  "UPDATE holds SET status = 'RELEASED', captured_minor = 1 WHERE id = ?",
                  hold));
    }
  }

  @Test
  void aCaptureMustPointToACaptureEntry() throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(APP)) {
      UUID entry = insertEntry(tx, "TRANSFER", null, alice, bob, 100);

      assertState(WRONG_ENTRY_TYPE, () -> capture(tx, hold, 100, entry));
    }
  }

  @Test
  void aCaptureEntryBelongsToOneHold() throws SQLException {
    UUID first = commitHold(100);
    UUID second = commitHold(100);
    try (Connection tx = begin(APP)) {
      UUID entry = insertEntry(tx, "CAPTURE", null, alice, bob, 100);
      capture(tx, first, 100, entry);

      assertState(UNIQUE_VIOLATION, () -> capture(tx, second, 100, entry));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void anExpiredHoldCannotBeCaptured(String role) throws SQLException {
    UUID hold = commitOverdueHold();
    try (Connection tx = begin(role)) {
      assertState(HOLD_EXPIRY, () -> capture(tx, hold, 100));
    }
  }

  @Test
  void aTransactionOpenedBeforeTheDeadlineCannotCaptureAfterIt() throws SQLException {
    try (Connection tx = begin(APP)) {
      // now() is fixed when the transaction begins, so it stays before this deadline.
      UUID hold = insertHold(tx, alice, bob, 100, "USD", "1 microsecond");
      assertThat(query(tx, "SELECT now() < expires_at FROM holds WHERE id = ?", hold))
          .isEqualTo("t");

      assertState(HOLD_EXPIRY, () -> capture(tx, hold, 100));
    }
  }

  @Test
  void onlyAnOverdueHoldCanExpire() throws SQLException {
    UUID current = commitHold(100);
    try (Connection tx = begin(APP)) {
      assertState(HOLD_EXPIRY, () -> finish(tx, current, "EXPIRED"));
    }

    UUID overdue = commitOverdueHold();
    try (Connection tx = begin(APP)) {
      finish(tx, overdue, "EXPIRED");
      tx.commit();
    }
    assertThat(holdState(overdue)).isEqualTo("EXPIRED");
  }

  @ParameterizedTest
  @CsvSource({
    "CAPTURED,ACTIVE", "CAPTURED,RELEASED", "CAPTURED,CAPTURED",
    "RELEASED,ACTIVE", "RELEASED,RELEASED", "RELEASED,CAPTURED",
    "EXPIRED,ACTIVE", "EXPIRED,RELEASED", "EXPIRED,CAPTURED"
  })
  void aFinishedHoldCannotChangeAgain(String from, String to) throws SQLException {
    UUID hold = "EXPIRED".equals(from) ? commitOverdueHold() : commitHold(100);
    try (Connection tx = begin(APP)) {
      moveTo(tx, hold, from);
      tx.commit();
    }

    for (String role : new String[] {APP, OWNER}) {
      try (Connection tx = begin(role)) {
        assertState(HOLD_CHANGE, () -> moveTo(tx, hold, to));
      }
    }
    assertThat(holdState(hold)).isEqualTo(from);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "status = 'ACTIVE'",
        "status = 'RELEASED', amount_minor = amount_minor + 1",
        "status = 'RELEASED', expires_at = expires_at + interval '1 day'",
        "status = 'RELEASED', created_at = created_at - interval '1 day'",
        "status = 'RELEASED', payer_account_id = payee_account_id,"
            + " payee_account_id = payer_account_id",
        "status = 'RELEASED', id = uuidv7()"
      })
  void finishingCannotChangeAnythingElse(String change) throws SQLException {
    UUID hold = commitHold(100);
    try (Connection tx = begin(OWNER)) {
      assertState(
          HOLD_CHANGE, () -> execute(tx, "UPDATE holds SET " + change + " WHERE id = ?", hold));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"DELETE FROM holds", "TRUNCATE holds"})
  void holdsCannotBeRemoved(String sql) throws SQLException {
    commitHold(100);
    try (Connection tx = begin(APP)) {
      assertState(PERMISSION_DENIED, () -> execute(tx, sql));
    }
    try (Connection tx = begin(OWNER)) {
      assertState(HOLD_CHANGE, () -> execute(tx, sql));
    }
  }

  @Test
  void aCaptureAndAReleaseCannotBothCommit() throws Exception {
    UUID hold = commitHold(100);

    assertThat(secondOutcome(tx -> capture(tx, hold, 100), tx -> finish(tx, hold, "RELEASED")))
        .isEqualTo(HOLD_CHANGE);
    assertThat(holdState(hold)).isEqualTo("CAPTURED");
  }

  private static void setBalance(Connection tx, UUID account, long balance) throws SQLException {
    execute(
        tx, "UPDATE account_balances SET balance_minor = ? WHERE account_id = ?", balance, account);
  }

  private static void setHeld(Connection tx, UUID account, long held) throws SQLException {
    execute(tx, "UPDATE account_balances SET held_minor = ? WHERE account_id = ?", held, account);
  }

  private void fundWithHeld(long balance, long held) throws SQLException {
    try (Connection tx = begin(APP)) {
      setBalance(tx, alice, balance);
      setHeld(tx, alice, held);
      tx.commit();
    }
  }

  private static UUID insertHold(
      Connection tx, UUID payer, UUID payee, long amount, String currency, String lifetime)
      throws SQLException {
    UUID hold = UUID.randomUUID();
    execute(
        tx,
        "INSERT INTO holds"
            + " (id, payer_account_id, payee_account_id, amount_minor, currency, expires_at)"
            + " VALUES (?, ?, ?, ?, ?, now() + CAST(? AS interval))",
        hold,
        payer,
        payee,
        amount,
        currency,
        lifetime);
    return hold;
  }

  private UUID commitHold(long amount) throws SQLException {
    try (Connection tx = begin(APP)) {
      UUID hold = insertHold(tx, alice, bob, amount, "USD", "7 days");
      tx.commit();
      return hold;
    }
  }

  /** Created 8 days ago and expired since yesterday. Only the owner can backdate a hold. */
  private UUID commitOverdueHold() throws SQLException {
    UUID hold = UUID.randomUUID();
    try (Connection tx = begin(OWNER)) {
      execute(
          tx,
          "INSERT INTO holds (id, payer_account_id, payee_account_id, amount_minor, currency,"
              + " created_at, expires_at)"
              + " VALUES (?, ?, ?, 100, 'USD', now() - interval '8 days', now() - interval '1 day')",
          hold,
          alice,
          bob);
      tx.commit();
    }
    return hold;
  }

  private void moveTo(Connection tx, UUID hold, String status) throws SQLException {
    if ("CAPTURED".equals(status)) {
      capture(tx, hold, 100);
    } else {
      finish(tx, hold, status);
    }
  }

  private static void finish(Connection tx, UUID hold, String status) throws SQLException {
    execute(tx, "UPDATE holds SET status = ? WHERE id = ?", status, hold);
  }

  private void capture(Connection tx, UUID hold, long amount) throws SQLException {
    capture(tx, hold, amount, insertEntry(tx, "CAPTURE", null, alice, bob, amount));
  }

  private static void capture(Connection tx, UUID hold, long amount, UUID entry)
      throws SQLException {
    execute(
        tx,
        "UPDATE holds SET status = 'CAPTURED', captured_minor = ?, capture_entry_id = ?"
            + " WHERE id = ?",
        amount,
        entry,
        hold);
  }

  private static String holdState(UUID hold) throws SQLException {
    return committed("SELECT status FROM holds WHERE id = ?", hold);
  }
}
