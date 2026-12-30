package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Alice is the payer and Bob the payee. */
class HoldServiceIT extends PaymentTestBase {

  // Long enough to reach the commit on a slow machine, short enough to wait for.
  private static final Duration SHORT = Duration.ofSeconds(2);

  @Test
  void creatingAHoldReservesTheMoneyWithoutMovingIt() {
    HoldChanged hold = changed(create(newKey(), 200));

    assertThat(hold)
        .isEqualTo(
            new HoldChanged(
                hold.holdId(),
                HoldStatus.ACTIVE,
                aliceAccount,
                bobAccount,
                usd(200),
                hold.expiresAt()));
    assertThat(hold.expiresAt())
        .isCloseTo(Instant.now().plus(7, ChronoUnit.DAYS), within(1, ChronoUnit.HOURS));
    assertHold(hold.holdId(), "ACTIVE", 200);
    assertBalances(500, 0);
    assertThat(postingsOn(aliceAccount)).isEqualTo(1); // only the opening deposit
  }

  @Test
  void theWholeAvailableBalanceCanBeHeldButNotOneCentMore() {
    assertRefused(Code.INSUFFICIENT_FUNDS, create(newKey(), 501));
    assertThat(heldOn(aliceAccount)).isZero();

    changed(create(newKey(), 500));
    assertThat(heldOn(aliceAccount)).isEqualTo(500);
  }

  @Test
  void aHoldNeedsTheCallersOwnAccountAndAnotherCustomerInTheSameCurrency() {
    UUID euros = accountService.openAccount(bob, "EUR");
    UUID funding =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")
            .query(UUID.class)
            .single();

    assertRefused(Code.ACCOUNT_NOT_FOUND, create(bob, aliceAccount, bobAccount, usd(1)));
    assertRefused(Code.ACCOUNT_NOT_FOUND, create(alice, UUID.randomUUID(), bobAccount, usd(1)));
    assertRefused(Code.ACCOUNT_NOT_FOUND, create(alice, aliceAccount, UUID.randomUUID(), usd(1)));
    assertRefused(Code.ACCOUNT_NOT_FOUND, create(alice, aliceAccount, funding, usd(1)));
    assertRefused(Code.SAME_ACCOUNT, create(alice, aliceAccount, aliceAccount, usd(1)));
    assertRefused(Code.CURRENCY_MISMATCH, create(alice, aliceAccount, euros, usd(1)));
    assertRefused(
        Code.CURRENCY_MISMATCH, create(alice, aliceAccount, bobAccount, new Money(1, "EUR")));
    assertRefused(Code.INVALID_AMOUNT, create(alice, aliceAccount, bobAccount, usd(0)));
    assertThat(heldOn(aliceAccount)).isZero();
  }

  @Test
  void aFullCapturePaysThePayee() {
    UUID hold = hold(200);

    Completed capture = moved(capture(newKey(), hold, 200));

    assertThat(capture)
        .isEqualTo(new Completed(capture.entryId(), null, aliceAccount, bobAccount, usd(200)));
    assertThat(typeOf(capture.entryId())).isEqualTo("CAPTURE");
    assertHold(hold, "CAPTURED", 0);
    assertBalances(300, 200);
  }

  @Test
  void aPartialCaptureReleasesTheRest() {
    UUID hold = hold(500);

    moved(capture(newKey(), hold, 120));

    assertHold(hold, "CAPTURED", 0);
    assertBalances(380, 120);
    // All of the rest can be spent again.
    aliceSends(380);
  }

  @Test
  void capturingMoreThanTheHoldIsRefusedAndTheHoldStaysUsable() {
    UUID hold = hold(200);

    assertRefused(Code.CAPTURE_EXCEEDS_HOLD, capture(newKey(), hold, 201));
    assertRefused(Code.INVALID_AMOUNT, capture(newKey(), hold, 0));
    assertRefused(
        Code.CURRENCY_MISMATCH,
        holdService.capture(new CaptureHoldCommand(bob, newKey(), hold, new Money(1, "EUR"))));

    assertHold(hold, "ACTIVE", 200);
    assertBalances(500, 0);
    moved(capture(newKey(), hold, 200));
  }

  @Test
  void releasingGivesAllOfItBack() {
    HoldChanged hold = changed(create(newKey(), 200));

    HoldChanged released = changed(release(newKey(), hold.holdId()));

    assertThat(released)
        .isEqualTo(
            new HoldChanged(
                hold.holdId(),
                HoldStatus.RELEASED,
                aliceAccount,
                bobAccount,
                usd(200),
                hold.expiresAt()));
    assertHold(hold.holdId(), "RELEASED", 0);
    assertBalances(500, 0);
  }

  @Test
  void aFinishedHoldCannotBeFinishedAgain() {
    UUID captured = hold(200);
    moved(capture(newKey(), captured, 50));
    UUID released = hold(100);
    changed(release(newKey(), released));

    assertRefused(Code.HOLD_NOT_ACTIVE, capture(newKey(), captured, 50));
    assertRefused(Code.HOLD_NOT_ACTIVE, release(newKey(), captured));
    assertRefused(Code.HOLD_NOT_ACTIVE, capture(newKey(), released, 50));
    assertRefused(Code.HOLD_NOT_ACTIVE, release(newKey(), released));
    assertBalances(450, 50);
  }

  @Test
  void onlyThePayeeCanFinishAHoldAndOthersCannotTellItExists() {
    UUID hold = hold(200);
    UUID stranger = UUID.randomUUID();
    openAccount(stranger);

    for (UUID caller : new UUID[] {alice, stranger}) {
      assertRefused(
          Code.HOLD_NOT_FOUND,
          holdService.capture(new CaptureHoldCommand(caller, newKey(), hold, usd(1))));
      // Not even by asking for too much.
      assertRefused(
          Code.HOLD_NOT_FOUND,
          holdService.capture(new CaptureHoldCommand(caller, newKey(), hold, usd(201))));
      assertRefused(
          Code.HOLD_NOT_FOUND, holdService.release(new ReleaseHoldCommand(caller, newKey(), hold)));
    }
    assertRefused(Code.HOLD_NOT_FOUND, capture(newKey(), UUID.randomUUID(), 1));
    assertRefused(Code.HOLD_NOT_FOUND, release(newKey(), UUID.randomUUID()));
    assertHold(hold, "ACTIVE", 200);
    assertBalances(500, 0);
  }

  @Test
  void replaysReturnTheFirstResultEvenAfterTheHoldHasMovedOn() {
    String createKey = newKey();
    String captureKey = newKey();
    String releaseKey = newKey();
    MoneyResult created = create(createKey, 200);
    UUID hold = changed(created).holdId();
    MoneyResult captured = capture(captureKey, hold, 150);
    UUID other = hold(100);
    MoneyResult released = release(releaseKey, other);

    assertThat(create(createKey, 200)).isEqualTo(created);
    assertThat(capture(captureKey, hold, 150)).isEqualTo(captured);
    assertThat(release(releaseKey, other)).isEqualTo(released);

    assertRefused(Code.IDEMPOTENCY_KEY_REUSED, create(createKey, 201));
    assertRefused(Code.IDEMPOTENCY_KEY_REUSED, capture(captureKey, hold, 151));
    assertRefused(Code.IDEMPOTENCY_KEY_REUSED, release(releaseKey, hold));
    assertBalances(350, 150);
    assertThat(heldOn(aliceAccount)).isZero();
  }

  @Test
  void theStoredResultOfAHoldNamesTheHoldAndNoEntry() {
    String key = newKey();
    HoldChanged hold = changed(create(key, 200));

    boolean asDocumented =
        jdbc.sql(
                """
                SELECT result - 'expiresAt' = jsonb_build_object(
                         'code', NULL, 'entryId', NULL, 'transferId', NULL,
                         'fromAccountId', CAST(:from AS text), 'toAccountId', CAST(:to AS text),
                         'amountMinor', 200, 'currency', 'USD',
                         'feeEntryId', NULL, 'feeMinor', NULL,
                         'holdId', CAST(:hold AS text), 'holdStatus', 'ACTIVE')
                  FROM idempotency_keys WHERE idempotency_key = :key
                """)
            .param("from", aliceAccount.toString())
            .param("to", bobAccount.toString())
            .param("hold", hold.holdId().toString())
            .param("key", key)
            .query(Boolean.class)
            .single();
    assertThat(asDocumented).as("%s", storedResult(key)).isTrue();
  }

  @Test
  void onlyTenHoldsForOnePayeeCanBeActive() throws SQLException {
    UUID first = hold(1);
    UUID second = hold(1);
    for (int i = 3; i <= 10; i++) {
      hold(1);
    }
    assertRefused(Code.TOO_MANY_HOLDS, create(newKey(), 1));
    assertThat(heldOn(aliceAccount)).isEqualTo(10);

    // Someone else can still be paid, and Bob can still hold money for Alice.
    UUID carolAccount = openAccount(UUID.randomUUID());
    assertThat(
            holdService.create(
                new CreateHoldCommand(alice, newKey(), aliceAccount, carolAccount, usd(1))))
        .isInstanceOf(HoldChanged.class);
    bobDeposits(5);
    assertThat(
            holdService.create(
                new CreateHoldCommand(bob, newKey(), bobAccount, aliceAccount, usd(1))))
        .isInstanceOf(HoldChanged.class);

    // Each one that ends makes room for one more. An overdue one does so before the job runs.
    moved(capture(newKey(), first, 1));
    hold(1);
    makeOverdue(second);
    hold(1);
    assertRefused(Code.TOO_MANY_HOLDS, create(newKey(), 1));
  }

  @Test
  void twoSimultaneousHoldsCannotBothTakeTheLastPlace() throws Exception {
    for (int i = 1; i <= 9; i++) {
      hold(1);
    }
    Pause pause = new Pause();

    Race<MoneyResult, MoneyResult> race =
        race(
            pause,
            () ->
                holdServiceOver(pause)
                    .create(
                        new CreateHoldCommand(alice, newKey(), aliceAccount, bobAccount, usd(1))),
            () -> create(newKey(), 1));

    assertThat(race.first()).isInstanceOf(HoldChanged.class);
    assertRefused(Code.TOO_MANY_HOLDS, race.second());
  }

  @Test
  void heldMoneyCannotBeSentOrHeldAgain() {
    hold(400);

    assertRefused(
        Code.INSUFFICIENT_FUNDS,
        transferService.transfer(
            new TransferCommand(alice, newKey(), aliceAccount, bobAccount, usd(101))));
    assertRefused(Code.INSUFFICIENT_FUNDS, create(newKey(), 101));

    aliceSends(100);
    assertBalances(400, 100);
  }

  @Test
  void heldMoneyCannotBeRefundedOrReversed() {
    Completed received = aliceSends(300);
    // Bob now holds all but 50 of it for Alice.
    HoldChanged hold =
        changed(
            holdService.create(
                new CreateHoldCommand(bob, newKey(), bobAccount, aliceAccount, usd(250))));

    assertRefused(
        Code.INSUFFICIENT_FUNDS,
        refundService.refund(new RefundCommand(bob, newKey(), received.transferId(), usd(51))));
    assertRefused(Code.REVERSAL_INSUFFICIENT_FUNDS, reverse(received.entryId()));
    assertBalances(200, 300);

    changed(holdService.release(new ReleaseHoldCommand(alice, newKey(), hold.holdId())));
    moved(reverse(received.entryId()));
    assertBalances(500, 0);
  }

  @Test
  void reversingACaptureReturnsTheMoneyAndLeavesTheHoldCaptured() {
    UUID hold = hold(200);
    Completed capture = moved(capture(newKey(), hold, 150));

    moved(reverse(capture.entryId()));

    assertBalances(500, 0);
    assertHold(hold, "CAPTURED", 0);
    assertRefused(Code.HOLD_NOT_ACTIVE, capture(newKey(), hold, 150));
  }

  @Test
  void anOverdueHoldIsRefusedTheSameWayBeforeAndAfterTheJobRuns() throws SQLException {
    UUID hold = hold(200);
    makeOverdue(hold);

    assertRefused(Code.HOLD_EXPIRED, capture(newKey(), hold, 200));
    assertRefused(Code.HOLD_EXPIRED, release(newKey(), hold));
    assertHold(hold, "ACTIVE", 200);

    assertThat(holdService.expireOverdue()).isPositive();
    assertHold(hold, "EXPIRED", 0);
    assertRefused(Code.HOLD_EXPIRED, capture(newKey(), hold, 200));
    assertRefused(Code.HOLD_EXPIRED, release(newKey(), hold));
    assertBalances(500, 0);
  }

  @Test
  void theJobLeavesOtherHoldsAlone() throws SQLException {
    UUID active = hold(100);
    UUID finished = hold(50);
    moved(capture(newKey(), finished, 50));
    makeOverdue(finished);

    holdService.expireOverdue();

    assertHold(active, "ACTIVE", 100);
    assertThat(statusOf(finished)).isEqualTo("CAPTURED");
  }

  @Test
  void oneHoldThatFailsDoesNotStopTheOthers() throws SQLException {
    holdService.expireOverdue(); // clears what other tests left, so the first one is ours
    UUID failing = hold(100);
    UUID next = hold(50);
    makeOverdue(failing);
    makeOverdue(next);
    AtomicBoolean failed = new AtomicBoolean();
    HoldService service =
        holdServiceOver(sql -> {
          if (sql.startsWith("UPDATE holds") && failed.compareAndSet(false, true)) {
            throw new SQLException("injected failure", "XX000");
          }
        });

    assertThat(service.expireOverdue()).isEqualTo(1);
    assertHold(failing, "ACTIVE", 100); // its held amount was rolled back with it
    assertThat(statusOf(next)).isEqualTo("EXPIRED");

    assertThat(service.expireOverdue()).isEqualTo(1);
    assertHold(failing, "EXPIRED", 0);
  }

  @Test
  void aDeadlinePassingDuringTheCaptureRollsItBackAndARetryIsToldItExpired() {
    UUID hold = changed(holdServiceOver(sql -> {}, SHORT).create(createCommand(200))).holdId();
    HoldService slow =
        holdServiceOver(sql -> {
          if (sql.startsWith("UPDATE holds")) {
            waitUntilOverdue(hold);
          }
        });
    CaptureHoldCommand command = new CaptureHoldCommand(bob, newKey(), hold, usd(200));

    assertThatThrownBy(() -> slow.capture(command)).hasStackTraceContaining("it expires at");

    assertThat(storedResult(command.idempotencyKey())).isEmpty();
    assertHold(hold, "ACTIVE", 200);
    assertBalances(500, 0);
    assertRefused(Code.HOLD_EXPIRED, holdService.capture(command));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyOneOfACaptureAndAReleaseWins(boolean captureFirst) throws Exception {
    UUID hold = hold(200);
    Pause pause = new Pause();
    HoldService pausing = holdServiceOver(pause);
    CaptureHoldCommand capture = new CaptureHoldCommand(bob, newKey(), hold, usd(200));
    ReleaseHoldCommand release = new ReleaseHoldCommand(bob, newKey(), hold);

    if (captureFirst) {
      Race<MoneyResult, MoneyResult> race =
          race(pause, () -> pausing.capture(capture), () -> holdService.release(release));
      moved(race.first());
      assertRefused(Code.HOLD_NOT_ACTIVE, race.second());
      assertHold(hold, "CAPTURED", 0);
      assertBalances(300, 200);
    } else {
      Race<MoneyResult, MoneyResult> race =
          race(pause, () -> pausing.release(release), () -> holdService.capture(capture));
      changed(race.first());
      assertRefused(Code.HOLD_NOT_ACTIVE, race.second());
      assertHold(hold, "RELEASED", 0);
      assertBalances(500, 0);
    }
  }

  @Test
  void twoSimultaneousCapturesWithDifferentKeysPayOnce() throws Exception {
    UUID hold = hold(200);
    Pause pause = new Pause();
    HoldService pausing = holdServiceOver(pause);

    Race<MoneyResult, MoneyResult> race =
        race(
            pause,
            () -> pausing.capture(new CaptureHoldCommand(bob, newKey(), hold, usd(80))),
            () -> capture(newKey(), hold, 80));

    moved(race.first());
    assertRefused(Code.HOLD_NOT_ACTIVE, race.second());
    assertHold(hold, "CAPTURED", 0);
    assertBalances(420, 80);
  }

  @Test
  void aCaptureThatBeatTheDeadlineIsLeftAloneByTheJob() throws Exception {
    int writesForOthers = writesOfAJobRunWithoutOurHold();
    AtomicInteger jobWrites = new AtomicInteger();
    HoldService job = holdServiceOver(sql -> countWrite(sql, jobWrites));
    Pause pause = new Pause();
    HoldService pausing = holdServiceOver(pause);
    UUID hold = changed(holdServiceOver(sql -> {}, SHORT).create(createCommand(200))).holdId();

    Race<MoneyResult, Integer> race =
        race(
            pause,
            () -> pausing.capture(new CaptureHoldCommand(bob, newKey(), hold, usd(200))),
            () -> waitUntilOverdue(hold),
            job::expireOverdue);

    moved(race.first());
    // It must see for itself that the hold is finished, not try and be stopped by PostgreSQL.
    assertThat(jobWrites).hasValue(writesForOthers);
    assertHold(hold, "CAPTURED", 0);
    assertBalances(300, 200);
  }

  @Test
  void aCaptureThatWaitedForTheJobIsToldTheHoldExpired() throws Exception {
    holdService.expireOverdue(); // so that the job's first commit is for this hold
    UUID hold = hold(200);
    makeOverdue(hold);
    Pause pause = new Pause();
    HoldService pausing = holdServiceOver(pause);

    Race<Integer, MoneyResult> race =
        race(pause, pausing::expireOverdue, () -> capture(newKey(), hold, 200));

    assertThat(race.first()).isEqualTo(1);
    assertRefused(Code.HOLD_EXPIRED, race.second());
    assertHold(hold, "EXPIRED", 0);
    assertBalances(500, 0);
  }

  @Test
  void twoJobsAtOnceGiveTheMoneyBackOnce() throws Exception {
    int writesForOthers = writesOfAJobRunWithoutOurHold();
    UUID hold = hold(200);
    hold(100); // still held afterwards, so giving 200 back twice would show
    makeOverdue(hold);
    Pause pause = new Pause();
    HoldService pausing = holdServiceOver(pause);

    AtomicInteger secondsWrites = new AtomicInteger();
    HoldService second = holdServiceOver(sql -> countWrite(sql, secondsWrites));

    Race<Integer, Integer> race = race(pause, pausing::expireOverdue, second::expireOverdue);

    assertThat(race.first()).isEqualTo(1);
    assertThat(race.second()).isZero();
    assertThat(secondsWrites).hasValue(writesForOthers);
    assertHold(hold, "EXPIRED", 100);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aHoldAndATransferCannotBothHaveTheLastMoney(boolean holdFirst) throws Exception {
    Pause pause = new Pause();
    TransferCommand transfer =
        new TransferCommand(alice, newKey(), aliceAccount, bobAccount, usd(500));

    if (holdFirst) {
      HoldService pausing = holdServiceOver(pause);
      Race<MoneyResult, MoneyResult> race =
          race(
              pause,
              () -> pausing.create(createCommand(500)),
              () -> transferService.transfer(transfer));
      changed(race.first());
      assertRefused(Code.INSUFFICIENT_FUNDS, race.second());
      assertThat(heldOn(aliceAccount)).isEqualTo(500);
      assertBalances(500, 0);
    } else {
      TransferService pausing = serviceOver(pause);
      Race<MoneyResult, MoneyResult> race =
          race(pause, () -> pausing.transfer(transfer), () -> create(newKey(), 500));
      moved(race.first());
      assertRefused(Code.INSUFFICIENT_FUNDS, race.second());
      assertThat(heldOn(aliceAccount)).isZero();
      assertBalances(0, 500);
    }
  }

  private UUID hold(long cents) {
    return changed(create(newKey(), cents)).holdId();
  }

  private CreateHoldCommand createCommand(long cents) {
    return new CreateHoldCommand(alice, newKey(), aliceAccount, bobAccount, usd(cents));
  }

  private MoneyResult create(String key, long cents) {
    return holdService.create(
        new CreateHoldCommand(alice, key, aliceAccount, bobAccount, usd(cents)));
  }

  private MoneyResult create(UUID caller, UUID payer, UUID payee, Money amount) {
    return holdService.create(new CreateHoldCommand(caller, newKey(), payer, payee, amount));
  }

  private MoneyResult capture(String key, UUID hold, long cents) {
    return holdService.capture(new CaptureHoldCommand(bob, key, hold, usd(cents)));
  }

  private MoneyResult release(String key, UUID hold) {
    return holdService.release(new ReleaseHoldCommand(bob, key, hold));
  }

  private static HoldChanged changed(MoneyResult result) {
    assertThat(result).isInstanceOf(HoldChanged.class);
    return (HoldChanged) result;
  }

  /**
   * Not always zero: tests of raw SQL leave overdue holds in this shared database that never raised
   * the held amount, so every run tries them and PostgreSQL refuses.
   */
  private int writesOfAJobRunWithoutOurHold() {
    holdService.expireOverdue(); // expires the ones that can be
    AtomicInteger writes = new AtomicInteger();
    holdServiceOver(sql -> countWrite(sql, writes)).expireOverdue();
    return writes.get();
  }

  private static void countWrite(String sql, AtomicInteger writes) {
    if (sql.startsWith("UPDATE")) {
      writes.incrementAndGet();
    }
  }

  private String statusOf(UUID hold) {
    return jdbc.sql("SELECT status FROM holds WHERE id = :id")
        .param("id", hold)
        .query(String.class)
        .single();
  }

  private void assertHold(UUID hold, String status, long heldOnAlice) {
    assertThat(statusOf(hold)).isEqualTo(status);
    assertThat(heldOn(aliceAccount)).isEqualTo(heldOnAlice);
  }

  /** Moves the hold 30 days into the past. Only a superuser can switch off triggers. */
  private static void makeOverdue(UUID hold) throws SQLException {
    try (Connection superuser = superuserConnection();
        Statement triggersOff = superuser.createStatement();
        PreparedStatement backdate =
            superuser.prepareStatement(
                "UPDATE holds SET created_at = created_at - interval '30 days',"
                    + " expires_at = expires_at - interval '30 days' WHERE id = ?")) {
      triggersOff.execute("SET session_replication_role = replica");
      backdate.setObject(1, hold);
      assertThat(backdate.executeUpdate()).isEqualTo(1);
    }
  }

  private void waitUntilOverdue(UUID hold) throws InterruptedException {
    while (!jdbc.sql("SELECT expires_at <= clock_timestamp() FROM holds WHERE id = :id")
        .param("id", hold)
        .query(Boolean.class)
        .single()) {
      Thread.sleep(20); // only paces the polling; the database clock is what is waited for
    }
  }
}
