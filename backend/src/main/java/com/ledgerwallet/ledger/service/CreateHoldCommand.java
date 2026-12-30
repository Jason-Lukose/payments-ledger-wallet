package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Reserve money in one of the caller's own accounts for another customer account to capture. */
public record CreateHoldCommand(
    UUID callerId, String idempotencyKey, UUID payerAccountId, UUID payeeAccountId, Money amount) {

  public CreateHoldCommand {
    if (callerId == null
        || idempotencyKey == null
        || payerAccountId == null
        || payeeAccountId == null
        || amount == null) {
      throw new IllegalArgumentException(
          "a hold needs a caller, a key, two accounts and an amount");
    }
  }

  /** Without the idempotency key and the amount, which must not be logged. */
  @Override
  public String toString() {
    return "CreateHoldCommand[callerId=" + callerId + "]";
  }
}
