package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class PaymentPropertiesTest {

  @Test
  void refusesAHoldWithoutDurationAndANegativeFee() {
    assertThatThrownBy(() -> new PaymentProperties(Duration.ZERO, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PaymentProperties(Duration.ofDays(7), -1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
