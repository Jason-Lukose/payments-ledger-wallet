package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** An application that freezes in the middle of a transfer must not block an account for ever. */
class StuckClientIT extends ServiceTestBase {

  @Test
  void aFrozenTransactionLosesItsLocksAndMovesNothing() throws Exception {
    UUID alice = UUID.randomUUID();
    UUID from = openFunded(alice, 500);
    UUID to = openAccount(UUID.randomUUID());
    CountDownLatch frozen = new CountDownLatch(1);
    CountDownLatch thaw = new CountDownLatch(1);
    LedgerProperties shortIdle =
        new LedgerProperties(properties.lockTimeout(), Duration.ofMillis(300), properties.retry());
    TransferService freezesBeforeCommit =
        serviceOver(
            sql -> {
              if (sql.equals("COMMIT")) {
                frozen.countDown();
                if (!thaw.await(20, TimeUnit.SECONDS)) {
                  throw new SQLException("the test never let the client continue");
                }
              }
            },
            shortIdle);

    try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
      Future<MoneyResult> stuck =
          thread.submit(() ->
              freezesBeforeCommit.transfer(
                  new TransferCommand(alice, newKey(), from, to, usd(100))));
      try {
        assertThat(frozen.await(10, TimeUnit.SECONDS)).isTrue();

        // The stuck client still holds the lock on this account until PostgreSQL ends it.
        MoneyResult other =
            transferService.transfer(new TransferCommand(alice, newKey(), from, to, usd(50)));
        assertThat(other).isInstanceOf(Completed.class);
      } finally {
        thaw.countDown();
      }
      assertThatThrownBy(() -> stuck.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class);
    }
    assertThat(balanceOf(from)).isEqualTo(450);
    assertThat(balanceOf(to)).isEqualTo(50);
  }
}
