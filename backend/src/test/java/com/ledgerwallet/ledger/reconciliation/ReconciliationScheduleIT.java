package com.ledgerwallet.ledger.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

/** The job runs by itself, and its log says which rows to look at. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(
    properties = {"ledger.reconciliation.enabled=true", "ledger.reconciliation.interval=50ms"})
class ReconciliationScheduleIT extends OwnDatabaseTestBase {

  private static final String ALARM = "The ledger does not add up";

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;

  @Test
  void aWrongBalanceIsReportedWithoutAnyoneAsking(CapturedOutput log) throws Exception {
    UUID owner = UUID.randomUUID();
    UUID account = accounts.openAccount(owner, "USD");
    transfers.deposit(new DepositCommand(owner, "deposit", account, new Money(500, "USD")));
    awaitInLog(log, "Reconciliation clean: 3 accounts, 1 entries");
    assertThat(log).doesNotContain(ALARM);

    addBehindTheLedgersBack(account, 987_654);

    awaitInLog(log, ALARM);
    String alarm = log.getAll().lines().filter(line -> line.contains(ALARM)).findFirst().get();
    assertThat(alarm)
        .contains("ERROR", "accounts with a wrong balance [" + account + "]", "currencies [USD]")
        .doesNotContain("987654", "988154"); // neither the difference nor the balance
  }

  private static void addBehindTheLedgersBack(UUID account, long amount) throws SQLException {
    try (Connection owner =
            DriverManager.getConnection(databaseUrl, "ledger_owner", OWNER_PASSWORD);
        Statement sql = owner.createStatement()) {
      sql.execute("SET session_replication_role = replica"); // no triggers
      sql.execute(
          "UPDATE account_balances SET balance_minor = balance_minor + %d WHERE account_id = '%s'"
              .formatted(amount, account));
    }
  }

  private static void awaitInLog(CapturedOutput log, String text) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!log.getAll().contains(text) && System.nanoTime() < deadline) {
      Thread.sleep(10); // only paces the polling
    }
    assertThat(log).contains(text);
  }
}
