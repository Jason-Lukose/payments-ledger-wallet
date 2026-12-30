package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConflictRetryTest {

  @Test
  void anInterruptStopsTheRetryingAndStaysSet() {
    ConflictRetry retry =
        new ConflictRetry(
            new LedgerProperties.Retry(5, Duration.ofSeconds(1), Duration.ofSeconds(1)));
    RuntimeException deadlock = new IllegalStateException(new SQLException("deadlock", "40P01"));
    AtomicInteger attempts = new AtomicInteger();

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() ->
              retry.run(() -> {
                attempts.incrementAndGet();
                throw deadlock;
              }))
          .isSameAs(deadlock);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(attempts).hasValue(1);
    } finally {
      Thread.interrupted(); // clear the flag for the tests that follow
    }
  }
}
