package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Send back some or all of a transfer, as its recipient. */
public record RefundCommand(UUID callerId, String idempotencyKey, UUID transferId, Money amount) {

  public RefundCommand {
    if (callerId == null || idempotencyKey == null || transferId == null || amount == null) {
      throw new IllegalArgumentException(
          "a refund needs a caller, a key, a transfer and an amount");
    }
  }
}
