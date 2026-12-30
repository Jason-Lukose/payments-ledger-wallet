package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Critical test 13: 100 simultaneous requests with one idempotency key. Runs on the default
 * connection pool (10 connections, 30s to get one), so 90 requests queue for a connection while 9
 * wait in PostgreSQL on the first one's key. Every one of them must still get the result: any
 * timeout fails the test.
 */
class SameKeyConcurrencyIT extends OwnDatabaseTestBase {

  private static final int REQUESTS = 100;

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;
  @Autowired DataSource dataSource;

  private final UUID alice = UUID.randomUUID();

  @Test
  void oneHundredCopiesOfARequestMakeOneTransfer() throws Exception {
    long entriesBefore = reconciliation.reconcile().entriesChecked();
    UUID from = open(alice);
    UUID to = open(UUID.randomUUID());
    // Enough for every copy to succeed, so only idempotency can stop 100 movements.
    deposit(from, 10_000);
    TransferCommand command = new TransferCommand(alice, key(), from, to, usd(100));

    List<MoneyResult> results = sendTogether(command);

    assertThat(results).hasSize(REQUESTS);
    UUID transferId =
        jdbc.sql("SELECT id FROM transfers WHERE from_account_id = :from")
            .param("from", from)
            .query(UUID.class)
            .single(); // exactly one row
    UUID entryId =
        jdbc.sql("SELECT entry_id FROM transfers WHERE id = :id")
            .param("id", transferId)
            .query(UUID.class)
            .single();
    Completed expected = new Completed(entryId, transferId, from, to, usd(100));
    assertThat(results).containsOnly(expected);
    assertThat(balance(from)).isEqualTo(9_900);
    assertThat(balance(to)).isEqualTo(100);
    assertThat(storedKeys(command.idempotencyKey())).isEqualTo(1);
    assertReconciled(entriesBefore + 2); // the deposit and the one transfer
  }

  @Test
  void oneHundredCopiesOfAnUnaffordableRequestAreRefusedAlikeAndMoveNothing() throws Exception {
    long entriesBefore = reconciliation.reconcile().entriesChecked();
    UUID from = open(alice);
    UUID to = open(UUID.randomUUID());
    deposit(from, 50);
    TransferCommand command = new TransferCommand(alice, key(), from, to, usd(100));

    List<MoneyResult> results = sendTogether(command);

    Rejected refused = new Rejected(Code.INSUFFICIENT_FUNDS);
    assertThat(results).isEqualTo(Collections.nCopies(REQUESTS, refused));
    assertThat(balance(from)).isEqualTo(50);
    assertThat(balance(to)).isZero();
    // Identical refusals alone would also happen without idempotency, so check the stored one:
    // one record, and it still answers after the money has arrived.
    assertThat(storedKeys(command.idempotencyKey())).isEqualTo(1);
    deposit(from, 1_000);
    assertThat(transfers.transfer(command)).isEqualTo(refused);
    assertThat(balance(from)).isEqualTo(1_050);
    assertThat(balance(to)).isZero();
    assertReconciled(entriesBefore + 2); // the two deposits only
  }

  /** Sends the command from 100 threads at once, all overlapping the first one's transaction. */
  private List<MoneyResult> sendTogether(TransferCommand command) throws Exception {
    HikariDataSource pool = (HikariDataSource) dataSource;
    int connections = pool.getMaximumPoolSize();
    List<Callable<MoneyResult>> requests =
        Collections.nCopies(REQUESTS, () -> transfers.transfer(command));

    long started = System.nanoTime();
    try (ConcurrentRunner.RowLock gate =
        new ConcurrentRunner.RowLock(databaseUrl, OWNER_PASSWORD, command.fromAccountId())) {
      List<MoneyResult> results =
          ConcurrentRunner.runTogether(
              REQUESTS,
              requests,
              () -> {
                // The first request cannot finish until every pooled connection has one stuck.
                gate.awaitBlocked(connections);
                gate.release();
              });
      System.out.printf(
          "%d requests, pool %d, connection timeout %dms: all answered in %dms%n",
          REQUESTS,
          connections,
          pool.getConnectionTimeout(),
          (System.nanoTime() - started) / 1_000_000);
      return results;
    }
  }

  private void assertReconciled(long entries) {
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.entriesChecked()).isEqualTo(entries);
  }

  private UUID open(UUID owner) {
    return accounts.openAccount(owner, "USD");
  }

  private void deposit(UUID account, long cents) {
    assertThat(transfers.deposit(new DepositCommand(alice, key(), account, usd(cents))))
        .isInstanceOf(Completed.class);
  }

  private long balance(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  private long storedKeys(String idempotencyKey) {
    return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
        .param("key", idempotencyKey)
        .query(Long.class)
        .single();
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }
}
