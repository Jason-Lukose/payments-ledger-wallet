package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Move money from one of the caller's own accounts to another customer account. */
public record TransferCommand(
    UUID callerId, String idempotencyKey, UUID fromAccountId, UUID toAccountId, Money amount) {

  public TransferCommand {
    if (callerId == null
        || idempotencyKey == null
        || fromAccountId == null
        || toAccountId == null
        || amount == null) {
      throw new IllegalArgumentException(
          "a transfer needs a caller, a key, two accounts and an amount");
    }
  }

  /** Without the idempotency key and the amount, which must not be logged. */
  @Override
  public String toString() {
    return "TransferCommand[callerId=" + callerId + "]";
  }
}
