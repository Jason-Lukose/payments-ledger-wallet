package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** Add test money to one of the caller's own accounts. */
public record DepositCommand(UUID callerId, UUID accountId, Money amount) {

  public DepositCommand {
    if (callerId == null || accountId == null || amount == null) {
      throw new IllegalArgumentException("a deposit needs a caller, an account and an amount");
    }
  }
}
