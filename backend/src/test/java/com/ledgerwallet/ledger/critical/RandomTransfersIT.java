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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Critical test 14: 1,000 random concurrent transfers among 20 accounts.
 *
 * <p>The requests come from a seed, which is printed. To use another one:
 *
 * <pre>MAVEN_ARGS=-Dledger.test.seed=42 make test T=RandomTransfersIT</pre>
 *
 * <p>The seed fixes the requests, not the order the threads run them in.
 *
 * <p>Deadlock retries are turned off here. Locking in account-id order is meant to prevent
 * deadlocks altogether, and the default retries would hide it if that stopped working.
 */
@SpringBootTest(properties = "ledger.retry.max-attempts=1")
class RandomTransfersIT extends OwnDatabaseTestBase {

  private static final long DEFAULT_SEED = 20_261_229L;
  private static final int ACCOUNTS = 20;
  private static final int TRANSFERS = 1_000;
  private static final int THREADS = 16;
  private static final long OPENING = 1_000;
  private static final int LARGEST_AMOUNT = 800;

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  @Test
  void aThousandConcurrentTransfersKeepEveryBalanceRight() throws Exception {
    long seed = Long.getLong("ledger.test.seed", DEFAULT_SEED);
    System.out.println("RandomTransfersIT seed: " + seed);
    Random random = new Random(seed);

    List<UUID> ids = new ArrayList<>();
    Map<UUID, UUID> owners = new HashMap<>();
    for (int i = 0; i < ACCOUNTS; i++) {
      UUID owner = UUID.randomUUID();
      UUID account = accounts.openAccount(owner, "USD");
      DepositCommand opening = new DepositCommand(owner, key(), account, usd(OPENING));
      assertThat(transfers.deposit(opening)).isInstanceOf(Completed.class);
      ids.add(account);
      owners.put(account, owner);
    }

    // Each pair is queued side by side and runs A to B and B to A, the classic deadlock shape.
    List<TransferCommand> commands = new ArrayList<>();
    while (commands.size() < TRANSFERS) {
      int a = random.nextInt(ACCOUNTS);
      int b = (a + 1 + random.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
      commands.add(command(random, owners, ids.get(a), ids.get(b)));
      commands.add(command(random, owners, ids.get(b), ids.get(a)));
    }
    List<Callable<MoneyResult>> tasks = new ArrayList<>();
    commands.forEach(command -> tasks.add(() -> transfers.transfer(command)));

    List<MoneyResult> results = ConcurrentRunner.runTogether(THREADS, tasks);

    Map<UUID, Long> expected = new HashMap<>();
    ids.forEach(id -> expected.put(id, OPENING));
    List<UUID> completed = new ArrayList<>();
    int refused = 0;
    for (int i = 0; i < results.size(); i++) {
      TransferCommand command = commands.get(i);
      if (results.get(i) instanceof Completed done) {
        completed.add(done.transferId());
        expected.merge(command.fromAccountId(), -command.amount().minorUnits(), Long::sum);
        expected.merge(command.toAccountId(), command.amount().minorUnits(), Long::sum);
      } else {
        assertThat(results.get(i)).isEqualTo(new Rejected(Code.INSUFFICIENT_FUNDS));
        refused++;
      }
    }
    System.out.printf("completed %d, insufficient funds %d%n", completed.size(), refused);
    assertThat(results).hasSize(TRANSFERS);
    assertThat(completed).isNotEmpty();
    assertThat(refused).isPositive();

    Map<UUID, Long> actual = new HashMap<>();
    jdbc.sql("SELECT account_id, balance_minor FROM account_balances WHERE account_id IN (:ids)")
        .param("ids", ids)
        .query(row -> {
          actual.put(row.getObject(1, UUID.class), row.getLong(2));
        });
    assertThat(actual.values().stream().mapToLong(Long::longValue).sum())
        .isEqualTo(ACCOUNTS * OPENING);
    assertThat(actual.values()).allSatisfy(balance -> assertThat(balance).isNotNegative());
    assertThat(actual).isEqualTo(expected);
    assertThat(jdbc.sql("SELECT id FROM transfers").query(UUID.class).list())
        .containsExactlyInAnyOrderElementsOf(completed);

    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.entriesChecked()).isEqualTo(ACCOUNTS + completed.size());
  }

  private static TransferCommand command(
      Random random, Map<UUID, UUID> owners, UUID from, UUID to) {
    long amount = 1L + random.nextInt(LARGEST_AMOUNT);
    return new TransferCommand(owners.get(from), key(), from, to, usd(amount));
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }
}
