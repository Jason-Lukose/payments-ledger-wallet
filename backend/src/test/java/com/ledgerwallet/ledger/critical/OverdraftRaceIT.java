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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Critical test 15: two transfers that each fit the balance but together exceed it. Both are held
 * at the sender's balance row until both are waiting, so every round is a real race.
 */
class OverdraftRaceIT extends OwnDatabaseTestBase {

  private static final int ROUNDS = 50;

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  @Test
  void exactlyOneOfTwoTransfersThatTogetherOverdrawSucceeds() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      UUID owner = UUID.randomUUID();
      UUID from = accounts.openAccount(owner, "USD");
      UUID first = accounts.openAccount(UUID.randomUUID(), "USD");
      UUID second = accounts.openAccount(UUID.randomUUID(), "USD");
      DepositCommand opening = new DepositCommand(owner, key(), from, usd(100));
      assertThat(transfers.deposit(opening)).isInstanceOf(Completed.class);
      TransferCommand sixty = new TransferCommand(owner, key(), from, first, usd(60));
      TransferCommand seventy = new TransferCommand(owner, key(), from, second, usd(70));
      List<Callable<MoneyResult>> both =
          List.of(() -> transfers.transfer(sixty), () -> transfers.transfer(seventy));

      List<MoneyResult> results;
      try (ConcurrentRunner.RowLock gate =
          new ConcurrentRunner.RowLock(databaseUrl, OWNER_PASSWORD, from)) {
        results =
            ConcurrentRunner.runTogether(
                2,
                both,
                () -> {
                  gate.awaitBlocked(2);
                  gate.release();
                });
      }

      String context = "round " + round + ": " + results;
      assertThat(results).as(context).filteredOn(r -> r instanceof Completed).hasSize(1);
      assertThat(results).as(context).contains(new Rejected(Code.INSUFFICIENT_FUNDS));
      boolean sixtyWon = results.get(0) instanceof Completed;
      assertThat(balance(from)).as(context).isEqualTo(sixtyWon ? 40 : 30);
      assertThat(balance(first)).as(context).isEqualTo(sixtyWon ? 60 : 0);
      assertThat(balance(second)).as(context).isEqualTo(sixtyWon ? 0 : 70);
      assertThat(
              jdbc.sql("SELECT count(*) FROM transfers WHERE from_account_id = :from")
                  .param("from", from)
                  .query(Long.class)
                  .single())
          .as(context)
          .isEqualTo(1);
    }

    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.entriesChecked()).isEqualTo(2 * ROUNDS); // a deposit and a transfer each
  }

  private long balance(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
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
