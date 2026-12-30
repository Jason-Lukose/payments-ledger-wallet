package com.ledgerwallet.ledger.service;

import java.util.UUID;

/** Give all of the held money back, as the payee. */
public record ReleaseHoldCommand(UUID callerId, String idempotencyKey, UUID holdId) {

  public ReleaseHoldCommand {
    if (callerId == null || idempotencyKey == null || holdId == null) {
      throw new IllegalArgumentException("a release needs a caller, a key and a hold");
    }
  }

  /** Without the idempotency key, which must not be logged. */
  @Override
  public String toString() {
    return "ReleaseHoldCommand[callerId=" + callerId + "]";
  }
}
