package com.ledgerwallet.ledger.service;

import java.util.UUID;

/**
 * Undo a posted entry. {@code callerId} is the operator correcting the mistake, not the owner of an
 * account in the entry.
 */
public record ReversalCommand(UUID callerId, String idempotencyKey, UUID entryId) {

  public ReversalCommand {
    if (callerId == null || idempotencyKey == null || entryId == null) {
      throw new IllegalArgumentException("a reversal needs a caller, a key and an entry");
    }
  }

  /** Without the idempotency key, which must not be logged. */
  @Override
  public String toString() {
    return "ReversalCommand[callerId=" + callerId + "]";
  }
}
