package com.ledgerwallet.ledger.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Limits for money transactions, set with {@code ledger.*} properties.
 *
 * @param lockTimeout how long one statement may wait for a lock before giving up
 * @param idleTimeout how long an open transaction may sit with no statement running before
 *     PostgreSQL ends it, so that a frozen application cannot hold its locks for ever
 */
@ConfigurationProperties("ledger")
public record LedgerProperties(
    @DefaultValue("5s") Duration lockTimeout,
    @DefaultValue("30s") Duration idleTimeout,
    @DefaultValue Retry retry) {

  public LedgerProperties {
    // PostgreSQL counts in milliseconds, and 0 would mean "wait for ever".
    if (lockTimeout.toMillis() < 1 || idleTimeout.toMillis() < 1) {
      throw new IllegalArgumentException(
          "ledger.lock-timeout and ledger.idle-timeout must be at least 1ms");
    }
  }

  /**
   * How a transaction that lost a deadlock or serialization conflict is retried.
   *
   * @param maxAttempts total attempts, including the first; 1 means never retry
   * @param baseDelay longest wait before the second attempt; it doubles for each one after
   * @param maxDelay ceiling for that doubling
   */
  public record Retry(
      @DefaultValue("5") int maxAttempts,
      @DefaultValue("10ms") Duration baseDelay,
      @DefaultValue("500ms") Duration maxDelay) {

    public Retry {
      if (maxAttempts < 1 || baseDelay.isNegative() || maxDelay.compareTo(baseDelay) < 0) {
        throw new IllegalArgumentException(
            "ledger.retry needs max-attempts >= 1 and 0 <= base-delay <= max-delay");
      }
    }
  }
}
