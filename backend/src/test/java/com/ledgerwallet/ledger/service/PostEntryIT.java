package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A failure at any step of posting an entry leaves no rows behind and no balance changed. */
class PostEntryIT extends PostgresTestBase {

  // Journal entry, two postings, two balance updates.
  private static final int WRITES = 5;

  @Autowired DataSource dataSource;
  @Autowired JdbcClient jdbc;

  private UUID from;
  private UUID to;

  @BeforeEach
  void createAccounts() {
    from =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")
            .query(UUID.class)
            .single();
    to = openAccount();
  }

  @Test
  void postsTheEntryAndUpdatesBothBalances() {
    long fundingBefore = balance(from);
    AtomicInteger writes = new AtomicInteger();

    UUID entry = post(sql -> countWrite(sql, writes));

    assertThat(writes).hasValue(WRITES);
    assertThat(balance(to)).isEqualTo(100);
    assertThat(balance(from)).isEqualTo(fundingBefore - 100);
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
  void refusesToWriteOutsideATransaction() {
    Ledger ledger = new Ledger(jdbc);

    assertThatThrownBy(() -> ledger.post(entry())).isInstanceOf(IllegalStateException.class);
  }

  private void assertNothingChangedBy(InterceptedDataSource.Hook hook) {
    long entries = count("journal_entries");
    long postings = count("postings");
    long fromBefore = balance(from);
    long toBefore = balance(to);

    assertThatThrownBy(() -> post(hook)).hasStackTraceContaining("injected failure");

    assertThat(count("journal_entries")).isEqualTo(entries);
    assertThat(count("postings")).isEqualTo(postings);
    assertThat(balance(from)).isEqualTo(fromBefore);
    assertThat(balance(to)).isEqualTo(toBefore);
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

  private static int countWrite(String sql, AtomicInteger writes) {
    boolean write = sql.startsWith("INSERT") || sql.startsWith("UPDATE");
    return write ? writes.incrementAndGet() : 0;
  }

  private UUID openAccount() {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO accounts (id, owner_id, kind, currency)"
                + " VALUES (:id, :owner, 'CUSTOMER', 'USD')")
        .param("id", id)
        .param("owner", UUID.randomUUID())
        .update();
    jdbc.sql("INSERT INTO account_balances (account_id, currency) VALUES (:id, 'USD')")
        .param("id", id)
        .update();
    return id;
  }

  private long balance(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }
}
