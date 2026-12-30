package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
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
  @Autowired SimpleAsyncTaskScheduler scheduler;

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

  /** Only a daemon thread lets a program end while the job is still scheduled. */
  @Test
  void theJobDoesNotKeepAFinishedProgramRunning() throws Exception {
    CompletableFuture<Boolean> daemon = new CompletableFuture<>();
    ScheduledFuture<?> job =
        scheduler.scheduleWithFixedDelay(
            () -> daemon.complete(Thread.currentThread().isDaemon()), Duration.ofDays(1));
    try {
      assertThat(daemon.get(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      job.cancel(true);
    }
  }

  private String statusOf(UUID holdId) {
    return jdbc.sql("SELECT status FROM holds WHERE id = :id")
        .param("id", holdId)
        .query(String.class)
        .single();
  }
}
