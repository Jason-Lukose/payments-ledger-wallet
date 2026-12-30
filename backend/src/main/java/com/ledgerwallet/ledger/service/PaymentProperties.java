package com.ledgerwallet.ledger.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * What payments cost and how long holds last, set with {@code ledger.*} properties.
 *
 * @param holdDuration how long after its creation a hold can still be captured
 * @param transferFee charged to the sender of each transfer, in the smallest unit of its currency
 */
@ConfigurationProperties("ledger")
public record PaymentProperties(
    @DefaultValue("7d") Duration holdDuration, @DefaultValue("0") long transferFee) {

  public PaymentProperties {
    if (holdDuration.toMillis() < 1) {
      throw new IllegalArgumentException("ledger.hold-duration must be at least 1ms");
    }
    if (transferFee < 0) {
      throw new IllegalArgumentException("ledger.transfer-fee cannot be negative");
    }
  }
}
