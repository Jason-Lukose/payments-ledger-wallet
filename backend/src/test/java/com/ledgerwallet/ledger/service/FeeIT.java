package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Alice has 500 cents and pays the fee; Bob always receives the full amount. */
class FeeIT extends PaymentTestBase {

  private static final int FEE = 3;

  // Key; the transfer's entry, two postings, two balances and row; the same again for the fee;
  // the stored result; COMMIT.
  private static final int STEPS = 15;

  private UUID feeIncome;
  private long incomeBefore;

  @BeforeEach
  void findFeeIncome() {
    feeIncome =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'FEE_INCOME' AND currency = 'USD'")
            .query(UUID.class)
            .single();
    incomeBefore = balanceOf(feeIncome);
  }

  @Test
  void byDefaultThereIsNoFeeAndNothingExtraIsPosted() {
    Completed transfer = aliceSends(100);

    assertThat(transfer.fee()).isNull();
    assertThat(postingsOn(aliceAccount)).isEqualTo(2); // the opening deposit and the transfer
    assertThat(feesOf(transfer.transferId())).isZero();
    assertIncome(0);
    assertBalances(400, 100);
  }

  @Test
  void withoutAFeeATransferDoesNotWaitForTheFeeAccount() throws SQLException {
    try (Connection outside = ownerConnection();
        PreparedStatement lock =
            outside.prepareStatement(
                "SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE")) {
      outside.setAutoCommit(false);
      lock.setObject(1, feeIncome);
      lock.execute();

      aliceSends(100); // would time out if it needed that row
    }
    assertBalances(400, 100);
  }

  @Test
  void aFeeIsChargedToTheSenderInItsOwnEntry() {
    Completed transfer = moved(send(FEE, newKey(), 100));

    assertThat(transfer.amount()).isEqualTo(usd(100));
    assertThat(transfer.fee().amount()).isEqualTo(usd(FEE));
    assertThat(transfer.fee().entryId()).isNotEqualTo(transfer.entryId());
    assertThat(typeOf(transfer.entryId())).isEqualTo("TRANSFER");
    assertThat(typeOf(transfer.fee().entryId())).isEqualTo("FEE");
    assertThat(
            jdbc.sql("SELECT entry_id FROM transfer_fees WHERE transfer_id = :id")
                .param("id", transfer.transferId())
                .query(UUID.class)
                .single())
        .isEqualTo(transfer.fee().entryId());
    assertIncome(FEE);
    assertBalances(397, 100);
  }

  @Test
  void theSenderNeedsTheAmountAndTheFee() {
    assertRefused(Code.INSUFFICIENT_FUNDS, send(FEE, newKey(), 498));
    assertBalances(500, 0);
    assertIncome(0);

    moved(send(FEE, newKey(), 497));
    assertBalances(0, 497);
    assertIncome(FEE);
  }

  @Test
  void anAmountAndFeeTooLargeToAddAreRefusedAsTooExpensive() {
    assertRefused(Code.INSUFFICIENT_FUNDS, send(FEE, newKey(), Long.MAX_VALUE));
    assertRefused(Code.INSUFFICIENT_FUNDS, send(Long.MAX_VALUE, newKey(), Long.MAX_VALUE));
    assertBalances(500, 0);
  }

  @Test
  void aFeeInACurrencyWithoutAFeeAccountIsRefused() {
    UUID from = accountService.openAccount(alice, "EUR");
    UUID to = accountService.openAccount(bob, "EUR");

    assertRefused(
        Code.UNSUPPORTED_CURRENCY,
        serviceCharging(FEE, sql -> {})
            .transfer(new TransferCommand(alice, newKey(), from, to, new Money(1, "EUR"))));
  }

  @Test
  void aReplayReturnsTheFeeChargedAtTheTime() {
    String charged = newKey();
    String free = newKey();
    MoneyResult withFee = send(FEE, charged, 100);
    MoneyResult withoutFee = send(0, free, 100);

    assertThat(send(0, charged, 100)).isEqualTo(withFee);
    assertThat(send(7, charged, 100)).isEqualTo(withFee);
    assertThat(send(7, free, 100)).isEqualTo(withoutFee);
    assertThat(moved(withFee).fee().amount()).isEqualTo(usd(FEE));
    assertIncome(FEE);
    assertBalances(297, 200);
  }

  @Test
  void aRefundDoesNotReturnTheFee() {
    Completed transfer = moved(send(FEE, newKey(), 100));

    moved(refundService.refund(new RefundCommand(bob, newKey(), transfer.transferId(), usd(100))));

    assertIncome(FEE);
    assertBalances(497, 0);
  }

  @Test
  void theTransferAndItsFeeAreReversedSeparately() {
    Completed transfer = moved(send(FEE, newKey(), 100));

    moved(reverse(transfer.entryId()));
    assertIncome(FEE);
    assertBalances(497, 0);

    moved(reverse(transfer.fee().entryId()));
    assertIncome(0);
    assertBalances(500, 0);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15})
  void aFailureAtAnyStepLeavesNeitherTheTransferNorTheFee(int failingStep) {
    String key = newKey();
    AtomicInteger steps = new AtomicInteger();
    TransferService failing =
        serviceCharging(
            FEE,
            sql -> {
              if (isStep(sql) && steps.incrementAndGet() == failingStep) {
                throw new SQLException("injected failure", "XX000");
              }
            });

    assertThatThrownBy(() -> failing.transfer(command(key, 100)))
        .hasStackTraceContaining("injected failure");

    assertThat(postingsOn(aliceAccount)).isEqualTo(1); // only the opening deposit
    assertThat(transfersFrom(aliceAccount)).isZero();
    assertThat(storedResult(key)).isEmpty();
    assertIncome(0);
    assertBalances(500, 0);
    moved(send(FEE, key, 100)); // and the key still works
  }

  @Test
  void aTransferWithAFeeHasExactlyTheStepsInjectedAbove() {
    AtomicInteger steps = new AtomicInteger();

    moved(
        serviceCharging(
                FEE,
                sql -> {
                  if (isStep(sql)) {
                    steps.incrementAndGet();
                  }
                })
            .transfer(command(newKey(), 100)));

    assertThat(steps).hasValue(STEPS);
  }

  private static boolean isStep(String sql) {
    return sql.startsWith("INSERT") || sql.startsWith("UPDATE") || sql.equals("COMMIT");
  }

  private TransferService serviceCharging(long feeCents, InterceptedDataSource.Hook hook) {
    Wiring over = wire(hook, properties);
    return new TransferService(
        over.client(),
        over.ledger(),
        over.executor(),
        new PaymentProperties(payments.holdDuration(), feeCents));
  }

  private MoneyResult send(long feeCents, String key, long cents) {
    return serviceCharging(feeCents, sql -> {}).transfer(command(key, cents));
  }

  private TransferCommand command(String key, long cents) {
    return new TransferCommand(alice, key, aliceAccount, bobAccount, usd(cents));
  }

  private long feesOf(UUID transferId) {
    return jdbc.sql("SELECT count(*) FROM transfer_fees WHERE transfer_id = :id")
        .param("id", transferId)
        .query(Long.class)
        .single();
  }

  private void assertIncome(long cents) {
    assertThat(balanceOf(feeIncome) - incomeBefore).as("fee income").isEqualTo(cents);
  }
}
