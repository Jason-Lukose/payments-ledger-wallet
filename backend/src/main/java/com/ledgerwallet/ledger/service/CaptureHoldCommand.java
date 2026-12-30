package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Take up to the held amount, as the payee. The rest goes back to the payer. */
public record CaptureHoldCommand(UUID callerId, String idempotencyKey, UUID holdId, Money amount) {

  public CaptureHoldCommand {
    if (callerId == null || idempotencyKey == null || holdId == null || amount == null) {
      throw new IllegalArgumentException("a capture needs a caller, a key, a hold and an amount");
    }
  }

  /** Without the idempotency key and the amount, which must not be logged. */
  @Override
  public String toString() {
    return "CaptureHoldCommand[callerId=" + callerId + "]";
  }
}
