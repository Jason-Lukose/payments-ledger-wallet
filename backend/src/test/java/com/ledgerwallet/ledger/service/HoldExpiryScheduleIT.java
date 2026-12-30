package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.TestPropertySource;

/** The job runs by itself. It has its own database, so it cannot expire other tests' holds. */
@TestPropertySource(
    properties = {
      "ledger.hold-expiry.enabled=true",
      "ledger.hold-expiry.interval=50ms",
      "ledger.hold-duration=100ms"
    })
class HoldExpiryScheduleIT extends OwnDatabaseTestBase {

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired HoldService holds;
  @Autowired JdbcClient jdbc;
  @Autowired ThreadPoolTaskScheduler scheduler;

  @Test
  void anOverdueHoldIsExpiredWithoutAnyoneAsking() throws InterruptedException {
    UUID alice = UUID.randomUUID();
    UUID payer = accounts.openAccount(alice, "USD");
    UUID payee = accounts.openAccount(UUID.randomUUID(), "USD");
    transfers.deposit(new DepositCommand(alice, "deposit", payer, new Money(500, "USD")));
    MoneyResult hold =
        holds.create(new CreateHoldCommand(alice, "hold", payer, payee, new Money(200, "USD")));

    UUID holdId = ((HoldChanged) hold).holdId();
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (statusOf(holdId).equals("ACTIVE") && System.nanoTime() < deadline) {
      Thread.sleep(10); // only paces the polling
    }

    assertThat(statusOf(holdId)).isEqualTo("EXPIRED");
    assertThat(
            jdbc.sql("SELECT held_minor FROM account_balances WHERE account_id = :id")
                .param("id", payer)
                .query(Long.class)
                .single())
        .isZero();
  }

  @Test
  void theJobDoesNotKeepAFinishedProgramRunning() {
    assertThat(scheduler.isDaemon()).isTrue();
  }

  private String statusOf(UUID holdId) {
    return jdbc.sql("SELECT status FROM holds WHERE id = :id")
        .param("id", holdId)
        .query(String.class)
        .single();
  }
}
