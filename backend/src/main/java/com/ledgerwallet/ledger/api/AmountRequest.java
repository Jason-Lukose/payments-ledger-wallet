package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.Money;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/**
 * An amount in the currency's smallest unit. {@code Long} and not {@code long}, so that a missing
 * amount is refused as missing and does not become zero.
 *
 * <p>Zero and negative amounts are refused here, before the key is stored: they can never be right,
 * just like 1.5. The ledger's own INVALID_AMOUNT stays behind this as a second check.
 */
record AmountRequest(
    @NotNull @Positive Long amountMinor, @NotNull @Pattern(regexp = CURRENCY) String currency) {

  static final String CURRENCY = "^[A-Z]{3}$";

  Money amount() {
    return new Money(amountMinor, currency);
  }

  /** What a client sent must not be logged. */
  @Override
  public String toString() {
    return "AmountRequest[hidden]";
  }
}
