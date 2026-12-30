package com.ledgerwallet.ledger.domain;

import java.util.UUID;

/**
 * One side of a journal entry. The direction carries the sign, so the amount is always positive.
 */
public record Posting(UUID accountId, Direction direction, Money amount) {

  public Posting {
    if (accountId == null || direction == null || amount == null) {
      throw new IllegalArgumentException("a posting needs an account, a direction and an amount");
    }
    if (!amount.isPositive()) {
      throw new IllegalArgumentException("posting amount must be positive: " + amount.minorUnits());
    }
  }

  /** The effect on the account balance: credits add, debits subtract. */
  public Money signedAmount() {
    return direction == Direction.CREDIT ? amount : amount.negated();
  }
}
