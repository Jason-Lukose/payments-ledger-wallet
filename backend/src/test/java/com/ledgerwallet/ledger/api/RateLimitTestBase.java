package com.ledgerwallet.ledger.api;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;

/** The rate limits of production, with a clock that only moves when a test moves it. */
@ActiveProfiles("production-rate-limits")
abstract class RateLimitTestBase extends WalletTestBase {

  // Written out again, not read from the settings, so that a changed default fails a test.
  static final int MONEY_BURST = 10;
  static final Duration MONEY_INTERVAL = Duration.ofSeconds(3);
  static final int LOOKUP_BURST = 10;
  static final Duration LOOKUP_INTERVAL = Duration.ofSeconds(6);

  private static final AtomicLong NOW = new AtomicLong();

  @TestBean TimeMeter rateLimitClock;

  static TimeMeter rateLimitClock() {
    return new TimeMeter() {
      @Override
      public long currentTimeNanos() {
        return NOW.get();
      }

      @Override
      public boolean isWallClockBased() {
        return false;
      }
    };
  }

  static void letPass(Duration time) {
    NOW.addAndGet(time.toNanos());
  }
}
