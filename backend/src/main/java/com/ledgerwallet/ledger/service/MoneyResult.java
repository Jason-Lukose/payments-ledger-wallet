package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.UUID;

/** What happened to a money operation. Expected refusals are results, not exceptions. */
public sealed interface MoneyResult {

  /**
   * The money moved. {@code transferId} is null for a deposit or reversal, which have no transfer
   * row.
   */
  record Completed(
      UUID entryId, UUID transferId, UUID fromAccountId, UUID toAccountId, Money amount)
      implements MoneyResult {}

  /** Nothing moved. */
  record Rejected(Code code) implements MoneyResult {}

  /** Stable codes: clients and stored results depend on these names, so never rename one. */
  enum Code {
    INSUFFICIENT_FUNDS,
    ACCOUNT_NOT_FOUND,
    CURRENCY_MISMATCH,
    UNSUPPORTED_CURRENCY,
    SAME_ACCOUNT,
    INVALID_AMOUNT,
    ENTRY_NOT_FOUND,
    ALREADY_REVERSED,
    /** The entry is itself a reversal. */
    ENTRY_NOT_REVERSIBLE,
    /** An account that would give the money back no longer has it. */
    REVERSAL_INSUFFICIENT_FUNDS,
    /** The key was already used for a different request. Never stored. */
    IDEMPOTENCY_KEY_REUSED
  }
}
