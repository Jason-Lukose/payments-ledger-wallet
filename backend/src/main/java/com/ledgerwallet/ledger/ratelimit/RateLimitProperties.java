package com.ledgerwallet.ledger.ratelimit;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How many requests one user may send, set with {@code ledger.rate-limit.*} properties. A burst is
 * how many can come at once. After that, one more is allowed each time the interval passes.
 *
 * <p>The defaults are far above what a person does by hand, and leave room for an app that repeats
 * a payment a few times on a bad connection. Lookups regain more slowly, because nobody looks up a
 * new person every few seconds for long, except to collect usernames.
 *
 * @param moneyBurst for everything that moves or reserves money
 * @param lookupBurst for finding out who a username belongs to
 */
@ConfigurationProperties("ledger.rate-limit")
record RateLimitProperties(
    @DefaultValue("10") int moneyBurst,
    @DefaultValue("3s") Duration moneyInterval,
    @DefaultValue("10") int lookupBurst,
    @DefaultValue("6s") Duration lookupInterval) {

  RateLimitProperties {
    if (moneyBurst < 1 || lookupBurst < 1) {
      throw new IllegalArgumentException("a ledger.rate-limit burst must be at least 1");
    }
    if (moneyInterval.toMillis() < 1 || lookupInterval.toMillis() < 1) {
      throw new IllegalArgumentException("a ledger.rate-limit interval must be at least 1ms");
    }
  }
}
