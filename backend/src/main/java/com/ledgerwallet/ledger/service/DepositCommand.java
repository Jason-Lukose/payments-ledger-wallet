package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Add test money to one of the caller's own accounts. */
public record DepositCommand(UUID callerId, String idempotencyKey, UUID accountId, Money amount) {

  public DepositCommand {
    if (callerId == null || idempotencyKey == null || accountId == null || amount == null) {
      throw new IllegalArgumentException(
          "a deposit needs a caller, a key, an account and an amount");
    }
  }

  /** Without the idempotency key and the amount, which must not be logged. */
  @Override
  public String toString() {
    return "DepositCommand[callerId=" + callerId + "]";
  }
}
