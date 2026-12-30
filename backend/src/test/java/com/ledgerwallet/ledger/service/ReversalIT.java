package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

class ReversalIT extends ServiceTestBase {

  @Autowired ReversalService reversalService;

  private final UUID operator = UUID.randomUUID();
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
  void reversingATransferRestoresBothBalancesAndLeavesTheOriginalRows() {
    Completed transfer = transfer(100);
    List<String> originalRows = rowsOf(transfer.entryId());

    Completed reversal = completed(reverse(newKey(), transfer.entryId()));

    assertThat(reversal).isEqualTo(new Completed(reversal.entryId(), null, to, from, usd(100)));
    assertThat(reversal.entryId()).isNotEqualTo(transfer.entryId());
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(balanceOf(to)).isZero();
    assertThat(reversedBy(transfer.entryId())).containsExactly(reversal.entryId());
    assertThat(rowsOf(transfer.entryId())).isEqualTo(originalRows);
  }

  @Test
  void reversingADepositTakesTheMoneyBackToTestFunding() {
    Completed deposit =
        completed(transferService.deposit(new DepositCommand(bob, newKey(), to, usd(70))));
    long fundingBefore = balanceOf(deposit.fromAccountId());

    Completed reversal = completed(reverse(newKey(), deposit.entryId()));

    assertThat(reversal.fromAccountId()).isEqualTo(to);
    assertThat(reversal.toAccountId()).isEqualTo(deposit.fromAccountId());
    assertThat(balanceOf(to)).isZero();
    assertThat(balanceOf(deposit.fromAccountId())).isEqualTo(fundingBefore + 70);
  }

  @Test
  void anEntryIsReversedOnlyOnce() {
    Completed transfer = transfer(100);
    reverse(newKey(), transfer.entryId());

    assertThat(reverse(newKey(), transfer.entryId()))
        .isEqualTo(new Rejected(Code.ALREADY_REVERSED));
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(reversedBy(transfer.entryId())).hasSize(1);
  }

  @Test
  void aReversalCannotBeReversed() {
    Completed reversal = completed(reverse(newKey(), transfer(100).entryId()));

    assertThat(reverse(newKey(), reversal.entryId()))
        .isEqualTo(new Rejected(Code.ENTRY_NOT_REVERSIBLE));
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(reversedBy(reversal.entryId())).isEmpty();
  }

  @Test
  void aRecipientOneCentShortMovesNothingAndTheSameKeyKeepsSayingSo() {
    Completed transfer = transfer(100);
    transferService.transfer(new TransferCommand(bob, newKey(), to, from, usd(1)));
    String key = newKey();

    assertThat(reverse(key, transfer.entryId()))
        .isEqualTo(new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS));
    assertThat(balanceOf(from)).isEqualTo(401);
    assertThat(balanceOf(to)).isEqualTo(99);
    assertThat(reversedBy(transfer.entryId())).isEmpty();

    transferService.deposit(new DepositCommand(bob, newKey(), to, usd(1)));

    assertThat(reverse(key, transfer.entryId()))
        .isEqualTo(new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS));
    assertThat(balanceOf(to)).isEqualTo(100);
    completed(reverse(newKey(), transfer.entryId()));
    assertThat(balanceOf(from)).isEqualTo(501);
    assertThat(balanceOf(to)).isZero();
  }

  @Test
  void aSpentDepositCannotBeReversed() {
    Completed deposit =
        completed(transferService.deposit(new DepositCommand(bob, newKey(), to, usd(70))));
    transferService.transfer(new TransferCommand(bob, newKey(), to, from, usd(1)));

    assertThat(reverse(newKey(), deposit.entryId()))
        .isEqualTo(new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS));
    assertThat(balanceOf(to)).isEqualTo(69);
  }

  @Test
  void aReplayReturnsTheSameResultAndAChangedRequestIsRefused() {
    Completed first = transfer(100);
    Completed second = transfer(50);
    String key = newKey();
    MoneyResult result = reverse(key, first.entryId());

    assertThat(reverse(key, first.entryId())).isEqualTo(result);
    assertThat(reverse(key, second.entryId())).isEqualTo(new Rejected(Code.IDEMPOTENCY_KEY_REUSED));
    assertThat(balanceOf(from)).isEqualTo(450);
    assertThat(balanceOf(to)).isEqualTo(50);
  }

  @Test
  void nobodyCanReverseAnEntryOfTheirOwnAccount() {
    Completed transfer =
        completed(
            transferService.transfer(new TransferCommand(alice, newKey(), from, to, usd(90))));

    for (UUID side : List.of(alice, bob)) {
      assertThat(reversalService.reverse(new ReversalCommand(side, newKey(), transfer.entryId())))
          .isEqualTo(new Rejected(Code.OWN_ENTRY_REVERSAL));
    }
    assertThat(balanceOf(from)).isEqualTo(410);
    assertThat(balanceOf(to)).isEqualTo(90);

    completed(reverse(newKey(), transfer.entryId())); // by someone else
    assertThat(balanceOf(from)).isEqualTo(500);
  }

  @Test
  void anUnknownEntryIsNotFound() {
    assertThat(reverse(newKey(), UUID.randomUUID())).isEqualTo(new Rejected(Code.ENTRY_NOT_FOUND));
  }

  @Test
  void twoSimultaneousReversalsWithDifferentKeysReverseOnce() throws Exception {
    Completed transfer = transfer(100);
    // Enough for two reversals, so only the once-per-entry rule can stop the second.
    transferService.deposit(new DepositCommand(bob, newKey(), to, usd(100)));
    CountDownLatch firstIsAboutToCommit = new CountDownLatch(1);
    CountDownLatch letFirstCommit = new CountDownLatch(1);
    ReversalService pausing =
        reversalServiceOver(sql -> {
          if (sql.equals("COMMIT")) {
            firstIsAboutToCommit.countDown();
            if (!letFirstCommit.await(20, TimeUnit.SECONDS)) {
              throw new SQLException("the test never released the commit");
            }
          }
        });

    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      Future<MoneyResult> first =
          threads.submit(
              () -> pausing.reverse(new ReversalCommand(operator, newKey(), transfer.entryId())));
      assertThat(firstIsAboutToCommit.await(10, TimeUnit.SECONDS)).isTrue();
      Future<MoneyResult> second = threads.submit(() -> reverse(newKey(), transfer.entryId()));

      awaitBlocked("FOR UPDATE OF b");
      assertThat(second.isDone()).isFalse();
      letFirstCommit.countDown();

      assertThat(first.get(10, TimeUnit.SECONDS)).isInstanceOf(Completed.class);
      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(new Rejected(Code.ALREADY_REVERSED));
    }
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(balanceOf(to)).isEqualTo(100);
    assertThat(reversedBy(transfer.entryId())).hasSize(1);
  }

  private Completed transfer(long cents) {
    return completed(
        transferService.transfer(new TransferCommand(alice, newKey(), from, to, usd(cents))));
  }

  private MoneyResult reverse(String key, UUID entryId) {
    return reversalService.reverse(new ReversalCommand(operator, key, entryId));
  }

  private static Completed completed(MoneyResult result) {
    assertThat(result).isInstanceOf(Completed.class);
    return (Completed) result;
  }

  private ReversalService reversalServiceOver(InterceptedDataSource.Hook hook) {
    DataSource intercepted = new InterceptedDataSource(dataSource, hook);
    JdbcClient client = JdbcClient.create(intercepted);
    return new ReversalService(
        client,
        new Ledger(client),
        new IdempotentExecutor(client, new JdbcTransactionManager(intercepted), properties));
  }

  private List<UUID> reversedBy(UUID entryId) {
    return jdbc.sql("SELECT id FROM journal_entries WHERE reverses_entry_id = :id")
        .param("id", entryId)
        .query(UUID.class)
        .list();
  }

  private List<String> rowsOf(UUID entryId) {
    return jdbc.sql(
            """
            SELECT e::text || p::text
              FROM journal_entries e
              JOIN postings p ON p.entry_id = e.id
             WHERE e.id = :id
             ORDER BY p.id
            """)
        .param("id", entryId)
        .query(String.class)
        .list();
  }
}
