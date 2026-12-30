package com.ledgerwallet.ledger.ratelimit;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One limit, counted separately for each user. A user's bucket starts full, each request takes a
 * token out, and one token comes back every interval.
 *
 * <p>The counts are in this server's memory. With several servers, each would have its own, and a
 * user could send the limit to every one of them; that needs a shared store (B6 in the plan).
 *
 * <p>The methods are synchronized, so a bucket cannot be dropped between finding it and using it.
 * Otherwise a user could empty a dropped bucket and then get a new, full one. The lock is held for
 * a tiny part of the time that a request takes.
 */
class RateLimiter {

  private static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);

  private final int burst;
  private final Duration interval;
  private final TimeMeter clock;
  private final Map<UUID, Bucket> buckets = new HashMap<>();
  private long lastCleanup;

  RateLimiter(int burst, Duration interval, TimeMeter clock) {
    this.burst = burst;
    this.interval = interval;
    this.clock = clock;
    this.lastCleanup = clock.currentTimeNanos();
  }

  /**
   * Counts one request. Returns 0 if it is allowed, and otherwise the seconds until one will be,
   * rounded up so that whoever waits that long is not refused again.
   */
  synchronized long secondsToWait(UUID user) {
    if (clock.currentTimeNanos() - lastCleanup >= CLEANUP_INTERVAL.toNanos()) {
      dropFullBuckets();
      lastCleanup = clock.currentTimeNanos();
    }
    ConsumptionProbe answer =
        buckets.computeIfAbsent(user, _ -> newBucket()).tryConsumeAndReturnRemaining(1);
    return answer.isConsumed()
        ? 0
        : Math.ceilDiv(answer.getNanosToWaitForRefill(), Duration.ofSeconds(1).toNanos());
  }

  /**
   * Keeps memory bounded: only users of the last few minutes have a bucket. A full bucket is the
   * same as a new one, so dropping it gives nobody anything extra.
   */
  synchronized void dropFullBuckets() {
    buckets.values().removeIf(bucket -> bucket.getAvailableTokens() == burst);
  }

  synchronized int bucketCount() {
    return buckets.size();
  }

  private Bucket newBucket() {
    return Bucket.builder()
        .addLimit(limit -> limit.capacity(burst).refillGreedy(1, interval))
        .withCustomTimePrecision(clock)
        .build();
  }
}
