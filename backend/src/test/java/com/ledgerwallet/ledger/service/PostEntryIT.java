package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A failure at any step of posting an entry leaves no rows behind and no balance changed. */
class PostEntryIT extends ServiceTestBase {

  // Journal entry, two postings, two balance updates.
  private static final int WRITES = 5;

  private UUID from;
  private UUID to;

  @BeforeEach
  void createAccounts() {
    from =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")
            .query(UUID.class)
            .single();
    to = openAccount(UUID.randomUUID());
  }

  @Test
  void postsTheEntryAndUpdatesBothBalances() {
    long fundingBefore = balanceOf(from);
    AtomicInteger writes = new AtomicInteger();

    UUID entry = post(sql -> countWrite(sql, writes));

    assertThat(writes).hasValue(WRITES);
    assertThat(balanceOf(to)).isEqualTo(100);
    assertThat(balanceOf(from)).isEqualTo(fundingBefore - 100);
    assertThat(
            jdbc.sql("SELECT count(*) FROM postings WHERE entry_id = :id")
                .param("id", entry)
                .query(Long.class)
                .single())
        .isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3, 4, 5})
  void aFailureAtAnyWriteLeavesNothingBehind(int failingWrite) {
    AtomicInteger writes = new AtomicInteger();

    assertNothingChangedBy(sql -> {
      if (countWrite(sql, writes) == failingWrite) {
        throw new SQLException("injected failure", "XX000");
      }
    });
  }

  @Test
  void aFailureAtCommitLeavesNothingBehind() {
    assertNothingChangedBy(sql -> {
      if (sql.equals("COMMIT")) {
        throw new SQLException("injected failure", "XX000");
      }
    });
  }

  @Test
  void aConstraintFailureDoesNotQuoteTheRow() {
    UUID poor = openFunded(UUID.randomUUID(), 77);
    UUID other = openAccount(UUID.randomUUID());
    Ledger ledger = new Ledger(jdbc);
    TransactionTemplate transaction =
        new TransactionTemplate(new JdbcTransactionManager(dataSource));

    // Skips the funds check on purpose, so that PostgreSQL's own check refuses it.
    assertThatThrownBy(() ->
            transaction.execute(status ->
                ledger.post(JournalEntry.move(EntryType.TRANSFER, poor, other, usd(100)))))
        .hasStackTraceContaining("account_balances_not_negative")
        .satisfies(failure -> {
          for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertThat(cause.getMessage())
                .doesNotContain("Failing row")
                .doesNotContain(poor.toString());
          }
        });
    assertThat(balanceOf(poor)).isEqualTo(77);
  }

  @Test
  void refusesToWriteOutsideATransaction() {
    Ledger ledger = new Ledger(jdbc);

    assertThatThrownBy(() -> ledger.post(entry())).isInstanceOf(IllegalStateException.class);
  }

  // Key, journal entry, two postings, two balances, transfer row, stored result, then commit.
  @ParameterizedTest
  @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9})
  void aFailureAtAnyStepOfATransferLeavesNothingAndTheKeyUnused(int failingStep) {
    UUID owner = UUID.randomUUID();
    UUID source = openFunded(owner, 500);
    TransferCommand command = new TransferCommand(owner, newKey(), source, to, usd(100));
    AtomicInteger steps = new AtomicInteger();
    long entries = count("journal_entries");
    long postings = count("postings");

    TransferService failing =
        serviceOver(sql -> {
          boolean step = sql.equals("COMMIT") || countsAsWrite(sql);
          if (step && steps.incrementAndGet() == failingStep) {
            throw new SQLException("injected failure", "XX000");
          }
        });
    assertThatThrownBy(() -> failing.transfer(command)).hasStackTraceContaining("injected failure");

    assertThat(count("journal_entries")).isEqualTo(entries);
    assertThat(count("postings")).isEqualTo(postings);
    assertThat(transfersFrom(source)).isZero();
    assertThat(balanceOf(source)).isEqualTo(500);
    assertThat(balanceOf(to)).isZero();
    assertThat(
            jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
                .param("key", command.idempotencyKey())
                .query(Long.class)
                .single())
        .isZero();
  }

  @Test
  void aTransferHasExactlyTheStepsInjectedAbove() {
    UUID owner = UUID.randomUUID();
    UUID source = openFunded(owner, 500);
    AtomicInteger steps = new AtomicInteger();

    serviceOver(
            sql -> {
              if (sql.equals("COMMIT") || countsAsWrite(sql)) {
                steps.incrementAndGet();
              }
            })
        .transfer(new TransferCommand(owner, newKey(), source, to, usd(100)));

    assertThat(steps).hasValue(9);
  }

  private void assertNothingChangedBy(InterceptedDataSource.Hook hook) {
    long entries = count("journal_entries");
    long postings = count("postings");
    long fromBefore = balanceOf(from);
    long toBefore = balanceOf(to);

    assertThatThrownBy(() -> post(hook)).hasStackTraceContaining("injected failure");

    assertThat(count("journal_entries")).isEqualTo(entries);
    assertThat(count("postings")).isEqualTo(postings);
    assertThat(balanceOf(from)).isEqualTo(fromBefore);
    assertThat(balanceOf(to)).isEqualTo(toBefore);
  }

  private UUID post(InterceptedDataSource.Hook hook) {
    DataSource intercepted = new InterceptedDataSource(dataSource, hook);
    Ledger ledger = new Ledger(JdbcClient.create(intercepted));
    return new TransactionTemplate(new JdbcTransactionManager(intercepted))
        .execute(status -> ledger.post(entry()));
  }

  private JournalEntry entry() {
    return JournalEntry.move(EntryType.DEPOSIT, from, to, new Money(100, "USD"));
  }

  private static boolean countsAsWrite(String sql) {
    return sql.startsWith("INSERT") || sql.startsWith("UPDATE");
  }

  private static int countWrite(String sql, AtomicInteger writes) {
    return countsAsWrite(sql) ? writes.incrementAndGet() : 0;
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }
}
