package com.ledgerwallet.ledger.service;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Runs a whole transaction again when PostgreSQL aborted it because of another transaction. The
 * {@code attempt} must open and commit its own transaction, so each try starts from nothing.
 *
 * <p>Only deadlocks and serialization failures are retried: PostgreSQL guarantees those rolled
 * back. A lost connection is not, because the commit may or may not have happened; the caller finds
 * out by sending the same idempotency key again.
 */
final class ConflictRetry {

  private static final String SERIALIZATION_FAILURE = "40001";
  private static final String DEADLOCK_DETECTED = "40P01";

  private final LedgerProperties.Retry settings;

  ConflictRetry(LedgerProperties.Retry settings) {
    this.settings = settings;
  }

  <T> T run(Supplier<T> attempt) {
    Duration ceiling = settings.baseDelay();
    for (int attemptNumber = 1; ; attemptNumber++) {
      try {
        return attempt.get();
      } catch (RuntimeException failure) {
        String state = sqlState(failure);
        boolean conflict = SERIALIZATION_FAILURE.equals(state) || DEADLOCK_DETECTED.equals(state);
        if (!conflict || attemptNumber >= settings.maxAttempts()) {
          throw failure;
        }
        pause(ceiling, failure);
        ceiling = min(ceiling.multipliedBy(2), settings.maxDelay());
      }
    }
  }

  /** The SQLSTATE of the database error behind this exception, or null if there is none. */
  static String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return sql.getSQLState();
      }
    }
    return null;
  }

  // "Full jitter": wait a random time between zero and the ceiling, so that transactions which
  // collided do not all come back at the same moment and collide again.
  private static void pause(Duration ceiling, RuntimeException failure) {
    long nanos = ThreadLocalRandom.current().nextLong(ceiling.toNanos() + 1);
    try {
      Thread.sleep(Duration.ofNanos(nanos));
    } catch (InterruptedException interrupted) {
      // Someone wants this thread to stop: keep the flag set for them and give up.
      Thread.currentThread().interrupt();
      failure.addSuppressed(interrupted);
      throw failure;
    }
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }
}
