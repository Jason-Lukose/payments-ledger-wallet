package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TransferServiceIT extends ServiceTestBase {

  private final UUID alice = UUID.randomUUID();
  private final UUID bob = UUID.randomUUID();
  private UUID from;
  private UUID to;

  @BeforeEach
  void openAccounts() {
    from = openFunded(alice, 500);
    to = openAccount(bob);
  }

  @Test
  void depositCreditsTheCallersOwnAccount() {
    MoneyResult result = transferService.deposit(new DepositCommand(bob, newKey(), to, usd(70)));

    assertThat(result)
        .isInstanceOfSatisfying(
            Completed.class,
            done -> {
              assertThat(done.toAccountId()).isEqualTo(to);
              assertThat(done.transferId()).isNull();
              assertThat(done.amount()).isEqualTo(usd(70));
            });
    assertThat(balanceOf(to)).isEqualTo(70);
  }

  @Test
  void depositIntoSomeoneElsesAccountIsRefused() {
    assertThat(transferService.deposit(new DepositCommand(alice, newKey(), to, usd(70))))
        .isEqualTo(new Rejected(Code.ACCOUNT_NOT_FOUND));
    assertThat(balanceOf(to)).isZero();
  }

  @Test
  void depositInTheWrongOrAnUnfundedCurrencyIsRefused() {
    assertThat(transferService.deposit(new DepositCommand(bob, newKey(), to, new Money(70, "EUR"))))
        .isEqualTo(new Rejected(Code.CURRENCY_MISMATCH));

    UUID euros = accountService.openAccount(bob, "EUR");
    assertThat(
            transferService.deposit(new DepositCommand(bob, newKey(), euros, new Money(70, "EUR"))))
        .isEqualTo(new Rejected(Code.UNSUPPORTED_CURRENCY));
  }

  @Test
  void movesMoneyAndRecordsTheTransfer() {
    MoneyResult result = transfer(alice, from, to, usd(200));

    assertThat(result)
        .isInstanceOfSatisfying(Completed.class, done -> assertThat(done.transferId()).isNotNull());
    assertThat(balanceOf(from)).isEqualTo(300);
    assertThat(balanceOf(to)).isEqualTo(200);
    assertThat(transfersFrom(from)).isEqualTo(1);
  }

  @Test
  void theWholeBalanceCanBeSent() {
    assertThat(transfer(alice, from, to, usd(500))).isInstanceOf(Completed.class);
    assertThat(balanceOf(from)).isZero();
  }

  @Test
  void oneCentMoreThanTheBalanceIsRefused() {
    assertRefused(Code.INSUFFICIENT_FUNDS, transfer(alice, from, to, usd(501)));
  }

  @Test
  void sendingToTheSameAccountIsRefused() {
    assertRefused(Code.SAME_ACCOUNT, transfer(alice, from, from, usd(1)));
  }

  @Test
  void unknownAccountsAreRefused() {
    assertRefused(Code.ACCOUNT_NOT_FOUND, transfer(alice, from, UUID.randomUUID(), usd(1)));
    assertRefused(Code.ACCOUNT_NOT_FOUND, transfer(alice, UUID.randomUUID(), to, usd(1)));
  }

  @Test
  void spendingFromSomeoneElsesAccountLooksLikeAnUnknownAccount() {
    assertRefused(Code.ACCOUNT_NOT_FOUND, transfer(bob, from, to, usd(1)));
  }

  @Test
  void theSystemFundingAccountCannotBePaidInto() {
    UUID funding =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")
            .query(UUID.class)
            .single();

    assertRefused(Code.ACCOUNT_NOT_FOUND, transfer(alice, from, funding, usd(1)));
  }

  @Test
  void theWrongCurrencyIsRefused() {
    UUID euros = accountService.openAccount(bob, "EUR");

    assertRefused(Code.CURRENCY_MISMATCH, transfer(alice, from, to, new Money(1, "EUR")));
    assertRefused(Code.CURRENCY_MISMATCH, transfer(alice, from, euros, usd(1)));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1, Long.MIN_VALUE})
  void zeroAndNegativeAmountsAreRefused(long cents) {
    assertRefused(Code.INVALID_AMOUNT, transfer(alice, from, to, usd(cents)));
    assertRefused(
        Code.INVALID_AMOUNT,
        transferService.deposit(new DepositCommand(alice, newKey(), from, usd(cents))));
  }

  @Test
  void aBalanceThatWouldOverflowThrowsAndMovesNothing() throws SQLException {
    // No sequence of real payments gets a balance this high, so set it directly and put it back.
    setBalance(to, Long.MAX_VALUE);
    try {
      assertThatThrownBy(() -> transfer(alice, from, to, usd(1)))
          .isInstanceOf(ArithmeticException.class);

      assertThat(balanceOf(from)).isEqualTo(500);
      assertThat(balanceOf(to)).isEqualTo(Long.MAX_VALUE);
      assertThat(transfersFrom(from)).isZero();
    } finally {
      setBalance(to, 0);
    }
  }

  @Test
  void onlyTheOwnerCanReadABalance() {
    assertThat(accountService.balance(alice, from)).contains(usd(500));
    assertThat(accountService.balance(bob, from)).isEmpty();
    assertThat(accountService.balance(alice, UUID.randomUUID())).isEmpty();
  }

  private MoneyResult transfer(UUID caller, UUID source, UUID destination, Money amount) {
    return transferService.transfer(
        new TransferCommand(caller, newKey(), source, destination, amount));
  }

  private void assertRefused(Code code, MoneyResult result) {
    assertThat(result).isEqualTo(new Rejected(code));
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(balanceOf(to)).isZero();
    assertThat(transfersFrom(from)).isZero();
    assertThat(postingsOn(from)).isEqualTo(1); // only the opening deposit
  }

  private static void setBalance(UUID account, long cents) throws SQLException {
    try (Connection owner = ownerConnection();
        PreparedStatement update =
            owner.prepareStatement(
                "UPDATE account_balances SET balance_minor = ? WHERE account_id = ?")) {
      update.setLong(1, cents);
      update.setObject(2, account);
      update.executeUpdate();
    }
  }
}
