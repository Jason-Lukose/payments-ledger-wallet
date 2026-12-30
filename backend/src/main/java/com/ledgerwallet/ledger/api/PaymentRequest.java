package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.Money;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** Pay someone, now (a transfer) or later (a hold). The money comes from the caller's wallet. */
record PaymentRequest(
    @NotNull @Pattern(regexp = "^[a-z0-9_]{3,30}$") String username,
    @NotNull @Positive Long amountMinor,
    @NotNull @Pattern(regexp = AmountRequest.CURRENCY) String currency) {

  Money amount() {
    return new Money(amountMinor, currency);
  }

  /** What a client sent must not be logged. */
  @Override
  public String toString() {
    return "PaymentRequest[hidden]";
  }
}
