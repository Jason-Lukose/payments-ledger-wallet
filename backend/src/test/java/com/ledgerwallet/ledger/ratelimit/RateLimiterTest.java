package com.ledgerwallet.ledger.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Dropping the buckets of idle users. {@code RateLimitIT} covers the limits themselves. */
class RateLimiterTest {

  private final AtomicLong now = new AtomicLong();
  private final UUID alice = UUID.randomUUID();
  private final UUID bob = UUID.randomUUID();

  @Test
  void anIdleUsersBucketIsDroppedOnceItIsFullAgain() {
    RateLimiter limiter = limiter(2, Duration.ofSeconds(3));
    for (int i = 0; i < 1_000; i++) {
      limiter.secondsToWait(UUID.randomUUID());
    }
    assertThat(limiter.bucketCount()).isEqualTo(1_000);

    pass(Duration.ofMinutes(1));
    limiter.secondsToWait(alice);

    assertThat(limiter.bucketCount()).isEqualTo(1);
  }

  @Test
  void aBucketThatIsNotFullIsKept() {
    RateLimiter limiter = limiter(2, Duration.ofMinutes(2));
    assertThat(limiter.secondsToWait(alice)).isZero();
    assertThat(limiter.secondsToWait(alice)).isZero();

    pass(Duration.ofMinutes(1));
    limiter.secondsToWait(bob); // runs the cleanup

    assertThat(limiter.secondsToWait(alice)).isEqualTo(60);
  }

  // A new bucket is full until its first request is counted, which is when it could be dropped by
  // mistake. So each round has a new limiter, and one allowed request that is sent twice.
  @Test
  void aBucketIsNeverDroppedWhileInUse() throws Exception {
    CyclicBarrier start = new CyclicBarrier(3);
    try (ExecutorService threads = Executors.newFixedThreadPool(3)) {
      for (int round = 0; round < 20_000; round++) {
        RateLimiter limiter = limiter(1, Duration.ofHours(1));
        AtomicInteger waiting = new AtomicInteger(2);
        Callable<Boolean> request =
            () -> {
              start.await();
              boolean allowed = limiter.secondsToWait(alice) == 0;
              waiting.decrementAndGet();
              return allowed;
            };
        Callable<Boolean> cleanup =
            () -> {
              start.await();
              while (waiting.get() > 0) {
                limiter.dropFullBuckets();
              }
              return false;
            };
        int allowed = 0;
        for (Future<Boolean> answer : threads.invokeAll(List.of(cleanup, request, request))) {
          allowed += answer.get() ? 1 : 0;
        }
        assertThat(allowed).isEqualTo(1);
      }
    }
  }

  private void pass(Duration time) {
    now.addAndGet(time.toNanos());
  }

  private RateLimiter limiter(int burst, Duration interval) {
    TimeMeter clock =
        new TimeMeter() {
          @Override
          public long currentTimeNanos() {
            return now.get();
          }

          @Override
          public boolean isWallClockBased() {
            return false;
          }
        };
    return new RateLimiter(burst, interval, clock);
  }
}
