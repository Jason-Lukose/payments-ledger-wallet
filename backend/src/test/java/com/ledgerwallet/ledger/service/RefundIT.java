package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Alice sent Bob 100 cents, so she has 400 left and only Bob can refund it. */
class RefundIT extends PaymentTestBase {

  private Completed transfer;

  @BeforeEach
  void sendMoney() {
    transfer = aliceSends(100);
  }

  @Test
  void aPartialRefundReturnsThatMuchInItsOwnEntry() {
    Completed refund = moved(refund(newKey(), 30));

    assertThat(refund)
        .isEqualTo(
            new Completed(
                refund.entryId(), transfer.transferId(), bobAccount, aliceAccount, usd(30)));
    assertThat(typeOf(refund.entryId())).isEqualTo("REFUND");
    assertBalances(430, 70);
  }

  @Test
  void refundsCanAddUpToExactlyTheTransferButNotOneCentMore() {
    bobDeposits(1000); // so that only the limit can refuse
    assertRefused(Code.REFUND_EXCEEDS_TRANSFER, refund(newKey(), 101));

    moved(refund(newKey(), 40));
    assertRefused(Code.REFUND_EXCEEDS_TRANSFER, refund(newKey(), 61));
    moved(refund(newKey(), 60));
    assertRefused(Code.REFUND_EXCEEDS_TRANSFER, refund(newKey(), 1));

    assertThat(refunded()).isEqualTo(100);
    assertBalances(500, 1000);
  }

  @Test
  void onlyTheRecipientCanRefundAndOthersCannotTellTheTransferExists() {
    UUID stranger = UUID.randomUUID();
    openFunded(stranger, 500);

    for (UUID caller : new UUID[] {alice, stranger}) {
      assertRefused(
          Code.TRANSFER_NOT_FOUND,
          refundService.refund(
              new RefundCommand(caller, newKey(), transfer.transferId(), usd(10))));
    }
    assertRefused(
        Code.TRANSFER_NOT_FOUND,
        refundService.refund(new RefundCommand(bob, newKey(), UUID.randomUUID(), usd(10))));
    assertBalances(400, 100);
  }

  @Test
  void anInvalidAmountOrCurrencyIsRefused() {
    assertRefused(Code.INVALID_AMOUNT, refund(newKey(), 0));
    assertRefused(Code.INVALID_AMOUNT, refund(newKey(), -1));
    assertRefused(
        Code.CURRENCY_MISMATCH,
        refundService.refund(
            new RefundCommand(bob, newKey(), transfer.transferId(), new Money(10, "EUR"))));
    assertRefused(Code.REFUND_EXCEEDS_TRANSFER, refund(newKey(), Long.MAX_VALUE));
    assertBalances(400, 100);
  }

  @Test
  void aRecipientWhoSpentTheMoneyCanRefundOnlyWhatIsLeft() {
    bobSends(1);

    assertRefused(Code.INSUFFICIENT_FUNDS, refund(newKey(), 100));
    assertBalances(401, 99);
    moved(refund(newKey(), 99));
    assertBalances(500, 0);
  }

  @Test
  void aReplayReturnsTheSameRefundAndMovesNothing() {
    String key = newKey();
    MoneyResult first = refund(key, 30);

    assertThat(refund(key, 30)).isEqualTo(first);
    assertRefused(Code.IDEMPOTENCY_KEY_REUSED, refund(key, 31));
    assertThat(refunded()).isEqualTo(30);
    assertBalances(430, 70);
  }

  @Test
  void aReversedTransferCannotBeRefunded() {
    moved(reverse(transfer.entryId()));
    bobDeposits(100);

    assertRefused(Code.ALREADY_REVERSED, refund(newKey(), 1));
    assertBalances(500, 100);
  }

  @Test
  void aPartlyRefundedTransferCannotBeReversed() {
    moved(refund(newKey(), 1));
    bobDeposits(1);

    assertRefused(Code.ALREADY_REFUNDED, reverse(transfer.entryId()));
    assertBalances(401, 100);
  }

  @Test
  void aRefundCannotBeReversed() {
    Completed refund = moved(refund(newKey(), 30));

    assertRefused(Code.ENTRY_NOT_REVERSIBLE, reverse(refund.entryId()));
    assertBalances(430, 70);
  }

  @Test
  void simultaneousRefundsCannotReturnMoreThanTheTransfer() throws Exception {
    bobDeposits(1000); // enough for both, so only the limit can stop the second
    Pause pause = new Pause();
    RefundService pausing = refundServiceOver(pause);

    Race<MoneyResult, MoneyResult> race =
        race(pause, () -> pausing.refund(command(newKey(), 60)), () -> refund(newKey(), 60));

    moved(race.first());
    assertRefused(Code.REFUND_EXCEEDS_TRANSFER, race.second());
    assertThat(refunded()).isEqualTo(60);
    assertBalances(460, 1040);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyOneOfARefundAndAReversalWins(boolean refundFirst) throws Exception {
    bobDeposits(1000); // enough for both
    Pause pause = new Pause();
    if (refundFirst) {
      RefundService pausing = refundServiceOver(pause);
      Race<MoneyResult, MoneyResult> race =
          race(
              pause,
              () -> pausing.refund(command(newKey(), 60)),
              () -> reverse(transfer.entryId()));
      moved(race.first());
      assertRefused(Code.ALREADY_REFUNDED, race.second());
      assertBalances(460, 1040);
    } else {
      ReversalService pausing = reversalServiceOver(pause);
      Race<MoneyResult, MoneyResult> race =
          race(
              pause,
              () -> pausing.reverse(new ReversalCommand(operator, newKey(), transfer.entryId())),
              () -> refund(newKey(), 60));
      moved(race.first());
      assertRefused(Code.ALREADY_REVERSED, race.second());
      assertThat(refunded()).isZero();
      assertBalances(500, 1000);
    }
  }

  private RefundCommand command(String key, long cents) {
    return new RefundCommand(bob, key, transfer.transferId(), usd(cents));
  }

  private MoneyResult refund(String key, long cents) {
    return refundService.refund(command(key, cents));
  }

  private long refunded() {
    return jdbc.sql("SELECT coalesce(sum(amount_minor), 0) FROM refunds WHERE transfer_id = :id")
        .param("id", transfer.transferId())
        .query(Long.class)
        .single();
  }
}
