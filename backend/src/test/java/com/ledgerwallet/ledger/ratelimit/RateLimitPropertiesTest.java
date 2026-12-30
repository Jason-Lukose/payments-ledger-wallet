package com.ledgerwallet.ledger.ratelimit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RateLimitPropertiesTest {

  @Test
  void refusesALimitThatWouldBlockEveryoneOrNobody() {
    Duration second = Duration.ofSeconds(1);
    assertThatThrownBy(() -> new RateLimitProperties(0, second, 1, second))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RateLimitProperties(1, second, 0, second))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RateLimitProperties(1, Duration.ZERO, 1, second))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RateLimitProperties(1, second, 1, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
