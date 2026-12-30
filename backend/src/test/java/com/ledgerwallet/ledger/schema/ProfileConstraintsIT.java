package com.ledgerwallet.ledger.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Profile shape, and that a profile's wallet belongs to the same user. */
class ProfileConstraintsIT extends RawSqlTestBase {

  private UUID subject;
  private UUID wallet;

  @BeforeEach
  void createWallet() throws SQLException {
    subject = UUID.randomUUID();
    wallet = createCustomer(subject, "USD");
  }

  @ParameterizedTest
  @ValueSource(strings = {"abc", "bob_42", "abcdefghijklmnopqrstuvwxyz0123"})
  void aValidUsernameIsAccepted(String username) throws SQLException {
    // Rolled back, so that these fixed names never clash with another test's.
    try (Connection tx = begin(APP)) {
      insertProfile(tx, subject, username, "Test User", wallet);
      execute(tx, "SET CONSTRAINTS ALL IMMEDIATE");
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "ab",
        "abcdefghijklmnopqrstuvwxyz01234",
        "Bob",
        "bob smith",
        "bob-smith",
        "bób",
        "bob\n",
        "bob\nbob"
      })
  void anInvalidUsernameIsRejected(String username) throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(CHECK_VIOLATION, () -> insertProfile(tx, subject, username, "Test User", wallet));
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 81})
  void aDisplayNameHas1To80Characters(int length) throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(
          CHECK_VIOLATION,
          () -> insertProfile(tx, subject, randomUsername(), "x".repeat(length), wallet));
    }
    try (Connection tx = begin(APP)) {
      insertProfile(tx, subject, randomUsername(), "é".repeat(80), wallet);
    }
  }

  @Test
  void aUsernameBelongsToOneUser() throws SQLException {
    String username = randomUsername();
    UUID other = UUID.randomUUID();
    UUID otherWallet = createCustomer(other, "USD");
    try (Connection tx = begin(APP)) {
      insertProfile(tx, subject, username, "Test User", wallet);

      assertState(
          UNIQUE_VIOLATION, () -> insertProfile(tx, other, username, "Test User", otherWallet));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {APP, OWNER})
  void aWalletMustBelongToTheSameUser(String role) throws SQLException {
    try (Connection tx = begin(role)) {
      // alice's account has another owner.
      insertProfile(tx, subject, randomUsername(), "Test User", alice);

      assertState(FOREIGN_KEY_VIOLATION, tx::commit);
    }
  }

  @Test
  void aSystemAccountCannotBeAWallet() throws SQLException {
    UUID funding = systemAccount("TEST_FUNDING");
    try (Connection tx = begin(APP)) {
      insertProfile(tx, subject, randomUsername(), "Test User", funding);

      assertState(FOREIGN_KEY_VIOLATION, tx::commit);
    }
  }

  @Test
  void aProfileNeedsAWallet() throws SQLException {
    try (Connection tx = begin(APP)) {
      assertState(
          NOT_NULL_VIOLATION,
          () -> insertProfile(tx, subject, randomUsername(), "Test User", null));
    }
  }

  @Test
  void simultaneousFirstSignInsCreateOneWallet() throws Exception {
    UUID newcomer = UUID.randomUUID();
    String username = randomUsername();

    assertThat(
            secondOutcome(
                tx -> firstSignIn(tx, newcomer, username),
                tx -> firstSignIn(tx, newcomer, username)))
        .isEqualTo("COMMITTED");

    assertThat(committed("SELECT count(*) FROM accounts WHERE owner_id = ?", newcomer))
        .isEqualTo("1");
    assertThat(
            committed(
                "SELECT count(*) FROM profiles p JOIN accounts a ON a.id = p.wallet_account_id"
                    + " WHERE a.owner_id = ?",
                newcomer))
        .isEqualTo("1");
  }

  /** The intended order: claim the profile first, and create the account only after winning. */
  private static void firstSignIn(Connection tx, UUID subject, String username)
      throws SQLException {
    UUID account = UUID.randomUUID();
    execute(
        tx,
        "INSERT INTO profiles (subject, username, display_name, wallet_account_id)"
            + " VALUES (?, ?, 'Test User', ?) ON CONFLICT (subject) DO NOTHING",
        subject,
        username,
        account);
    String stored = query(tx, "SELECT wallet_account_id FROM profiles WHERE subject = ?", subject);
    if (account.toString().equals(stored)) {
      insertCustomer(tx, account, subject, "USD");
    }
  }

  private static void insertProfile(
      Connection tx, UUID subject, String username, String displayName, UUID wallet)
      throws SQLException {
    execute(
        tx,
        "INSERT INTO profiles (subject, username, display_name, wallet_account_id)"
            + " VALUES (?, ?, ?, ?)",
        subject,
        username,
        displayName,
        wallet);
  }

  private static String randomUsername() {
    return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
  }
}
