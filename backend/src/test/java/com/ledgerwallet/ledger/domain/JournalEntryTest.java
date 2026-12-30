package com.ledgerwallet.ledger.domain;

import static com.ledgerwallet.ledger.domain.Direction.CREDIT;
import static com.ledgerwallet.ledger.domain.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JournalEntryTest {

  private static final UUID ALICE = UUID.randomUUID();
  private static final UUID BOB = UUID.randomUUID();
  private static final UUID CAROL = UUID.randomUUID();

  @Test
  void moveTakesFromOneAccountAndGivesToTheOther() {
    JournalEntry entry = JournalEntry.move(EntryType.TRANSFER, ALICE, BOB, usd(30));

    assertThat(entry.netByAccount()).containsEntry(ALICE, usd(-30)).containsEntry(BOB, usd(30));
  }

  @Test
  void netsSeveralPostingsOnOneAccount() {
    JournalEntry entry =
        transfer(debit(ALICE, 10), debit(ALICE, 5), credit(BOB, 12), credit(CAROL, 3));

    assertThat(entry.netByAccount())
        .hasSize(3)
        .containsEntry(ALICE, usd(-15))
        .containsEntry(BOB, usd(12))
        .containsEntry(CAROL, usd(3));
  }

  @Test
  void refusesUnbalancedPostings() {
    assertThatThrownBy(() -> transfer(debit(ALICE, 10), credit(BOB, 9)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> transfer(debit(ALICE, 10), debit(BOB, 10)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesFewerThanTwoPostings() {
    assertThatThrownBy(() -> transfer(debit(ALICE, 10)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> transfer()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesMixedCurrencies() {
    Posting euros = new Posting(BOB, CREDIT, new Money(10, "EUR"));

    assertThatThrownBy(() -> transfer(debit(ALICE, 10), euros))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -10})
  void cannotMoveZeroOrNegativeAmounts(long minorUnits) {
    assertThatThrownBy(() -> JournalEntry.move(EntryType.TRANSFER, ALICE, BOB, usd(minorUnits)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void overflowingDebitsOrCreditsThrowInsteadOfWrapping() {
    assertThatThrownBy(() -> transfer(debit(ALICE, Long.MAX_VALUE), debit(BOB, 1)))
        .isInstanceOf(ArithmeticException.class);
    assertThatThrownBy(() -> transfer(credit(ALICE, Long.MAX_VALUE), credit(BOB, 1)))
        .isInstanceOf(ArithmeticException.class);
  }

  @Test
  void laterChangesToTheCallersListDoNotReachTheEntry() {
    List<Posting> postings = new ArrayList<>(List.of(debit(ALICE, 10), credit(BOB, 10)));
    JournalEntry entry = new JournalEntry(EntryType.TRANSFER, "USD", postings, null);

    postings.add(credit(CAROL, 99));

    assertThat(entry.postings()).containsExactly(debit(ALICE, 10), credit(BOB, 10));
    assertThatThrownBy(() -> entry.postings().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void onlyAReversalNamesAnotherEntry() {
    List<Posting> postings = List.of(debit(ALICE, 10), credit(BOB, 10));

    assertThatThrownBy(() -> new JournalEntry(EntryType.REVERSAL, "USD", postings, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new JournalEntry(EntryType.TRANSFER, "USD", postings, UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aReversalNetsToZeroWithTheOriginal() {
    UUID originalId = UUID.randomUUID();
    JournalEntry original = transfer(debit(ALICE, 15), credit(BOB, 12), credit(CAROL, 3));

    JournalEntry reversal = JournalEntry.reversalOf(originalId, original);

    assertThat(reversal.type()).isEqualTo(EntryType.REVERSAL);
    assertThat(reversal.reversesEntryId()).isEqualTo(originalId);
    original
        .netByAccount()
        .forEach((account, change) ->
            assertThat(change.plus(reversal.netByAccount().get(account))).isEqualTo(usd(0)));
  }

  @Test
  void aReversalCannotBeReversed() {
    JournalEntry original = JournalEntry.move(EntryType.DEPOSIT, ALICE, BOB, usd(10));
    JournalEntry reversal = JournalEntry.reversalOf(UUID.randomUUID(), original);

    assertThatThrownBy(() -> JournalEntry.reversalOf(UUID.randomUUID(), reversal))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aRefundCannotBeReversed() {
    JournalEntry refund = JournalEntry.move(EntryType.REFUND, ALICE, BOB, usd(10));

    assertThatThrownBy(() -> JournalEntry.reversalOf(UUID.randomUUID(), refund))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void ordersAccountsAsPostgresDoesEvenWhenTheHighBitIsSet() {
    UUID lowest = UUID.fromString("00000000-0000-0000-0000-000000000001");
    UUID lowHalfHighBit = UUID.fromString("00000000-0000-0000-8000-000000000000");
    UUID highHalfHighBit = UUID.fromString("80000000-0000-0000-0000-000000000000");
    UUID highest = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");

    JournalEntry entry =
        transfer(
            debit(highest, 1),
            debit(lowHalfHighBit, 1),
            credit(highHalfHighBit, 1),
            credit(lowest, 1));

    assertThat(entry.netByAccount().keySet())
        .containsExactly(lowest, lowHalfHighBit, highHalfHighBit, highest);
  }

  private static JournalEntry transfer(Posting... postings) {
    return new JournalEntry(EntryType.TRANSFER, "USD", List.of(postings), null);
  }

  private static Posting debit(UUID account, long minorUnits) {
    return new Posting(account, DEBIT, usd(minorUnits));
  }

  private static Posting credit(UUID account, long minorUnits) {
    return new Posting(account, CREDIT, usd(minorUnits));
  }

  private static Money usd(long minorUnits) {
    return new Money(minorUnits, "USD");
  }
}
