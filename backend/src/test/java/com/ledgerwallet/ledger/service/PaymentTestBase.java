package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Shared by the hold, refund and fee tests: Alice has 500 cents, Bob has none, and after every test
 * no money has been made or lost and the held amounts match the active holds.
 */
abstract class PaymentTestBase extends ServiceTestBase {

  @Autowired HoldService holdService;
  @Autowired RefundService refundService;
  @Autowired ReversalService reversalService;

  final UUID operator = UUID.randomUUID();
  final UUID alice = UUID.randomUUID();
  final UUID bob = UUID.randomUUID();
  UUID aliceAccount;
  UUID bobAccount;

  private List<String> totalsBefore;

  @BeforeEach
  void openAccounts() {
    totalsBefore = totals();
    aliceAccount = openFunded(alice, 500);
    bobAccount = openAccount(bob);
  }

  @AfterEach
  void moneyIsConservedAndHeldAmountsMatchTheHolds() {
    // Not compared with zero: tests of raw SQL leave made-up balances in this shared database.
    assertThat(totals()).isEqualTo(totalsBefore);
    for (UUID account : List.of(aliceAccount, bobAccount)) {
      assertThat(heldOn(account)).isEqualTo(activeHoldsOf(account));
    }
  }

  private List<String> totals() {
    return jdbc.sql(
            """
            SELECT currency || ' ' || sum(balance_minor) FROM account_balances
             GROUP BY currency HAVING sum(balance_minor) <> 0
             ORDER BY currency
            """)
        .query(String.class)
        .list();
  }

  private long activeHoldsOf(UUID account) {
    return jdbc.sql(
            """
            SELECT coalesce(sum(amount_minor), 0) FROM holds
             WHERE payer_account_id = :id AND status = 'ACTIVE'
            """)
        .param("id", account)
        .query(Long.class)
        .single();
  }

  long heldOn(UUID account) {
    return jdbc.sql("SELECT held_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  void assertBalances(long alices, long bobs) {
    assertThat(balanceOf(aliceAccount)).as("Alice's balance").isEqualTo(alices);
    assertThat(balanceOf(bobAccount)).as("Bob's balance").isEqualTo(bobs);
  }

  static void assertRefused(Code code, MoneyResult result) {
    assertThat(result).isEqualTo(new Rejected(code));
  }

  static Completed moved(MoneyResult result) {
    assertThat(result).isInstanceOf(Completed.class);
    return (Completed) result;
  }

  Completed aliceSends(long cents) {
    return moved(
        transferService.transfer(
            new TransferCommand(alice, newKey(), aliceAccount, bobAccount, usd(cents))));
  }

  Completed bobSends(long cents) {
    return moved(
        transferService.transfer(
            new TransferCommand(bob, newKey(), bobAccount, aliceAccount, usd(cents))));
  }

  void bobDeposits(long cents) {
    moved(transferService.deposit(new DepositCommand(bob, newKey(), bobAccount, usd(cents))));
  }

  MoneyResult reverse(UUID entryId) {
    return reversalService.reverse(new ReversalCommand(operator, newKey(), entryId));
  }

  String typeOf(UUID entryId) {
    return jdbc.sql("SELECT type FROM journal_entries WHERE id = :id")
        .param("id", entryId)
        .query(String.class)
        .single();
  }

  /** The stored result of a key, or empty if the key was not stored. */
  List<String> storedResult(String key) {
    return jdbc.sql("SELECT result::text FROM idempotency_keys WHERE idempotency_key = :key")
        .param("key", key)
        .query(String.class)
        .list();
  }

  HoldService holdServiceOver(InterceptedDataSource.Hook hook, Duration holdDuration) {
    Wiring over = wire(hook, properties);
    return new HoldService(
        over.client(), over.ledger(), over.executor(), new PaymentProperties(holdDuration, 0));
  }

  HoldService holdServiceOver(InterceptedDataSource.Hook hook) {
    return holdServiceOver(hook, payments.holdDuration());
  }

  RefundService refundServiceOver(InterceptedDataSource.Hook hook) {
    Wiring over = wire(hook, properties);
    return new RefundService(over.client(), over.ledger(), over.executor());
  }

  ReversalService reversalServiceOver(InterceptedDataSource.Hook hook) {
    Wiring over = wire(hook, properties);
    return new ReversalService(over.client(), over.ledger(), over.executor());
  }

  /** Stops a request just before its first COMMIT, holding all its locks, until released. */
  static final class Pause implements InterceptedDataSource.Hook {

    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    @Override
    public void before(String sql) throws Exception {
      if (sql.equals("COMMIT")) {
        reached.countDown();
        if (!released.await(20, TimeUnit.SECONDS)) {
          throw new SQLException("the test never released the commit");
        }
      }
    }
  }

  record Race<A, B>(A first, B second) {}

  interface Step {
    void run() throws Exception;
  }

  static <A, B> Race<A, B> race(Pause pause, Callable<A> first, Callable<B> second)
      throws Exception {
    return race(pause, first, () -> {}, second);
  }

  /**
   * Runs {@code first}, whose service must be wired over {@code pause}, up to its commit, then
   * {@code whilePaused}, then starts {@code second}. The first commits only once PostgreSQL reports
   * the second one stuck behind it, waiting for a balance.
   */
  static <A, B> Race<A, B> race(
      Pause pause, Callable<A> first, Step whilePaused, Callable<B> second) throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      try {
        Future<A> firstResult = threads.submit(first);
        assertThat(pause.reached.await(10, TimeUnit.SECONDS)).isTrue();
        whilePaused.run();
        Future<B> secondResult = threads.submit(second);
        awaitBlocked("FOR UPDATE OF b");
        assertThat(secondResult.isDone()).isFalse();
        pause.released.countDown();
        return new Race<>(
            firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS));
      } finally {
        pause.released.countDown(); // so that closing the executor never waits for a paused thread
      }
    }
  }
}
