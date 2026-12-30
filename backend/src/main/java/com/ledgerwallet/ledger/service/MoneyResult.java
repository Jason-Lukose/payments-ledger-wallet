package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.domain.Money;
import java.time.Instant;
import java.util.UUID;

/** What happened to a money operation. Expected refusals are results, not exceptions. */
public sealed interface MoneyResult {

  /**
   * The money moved. {@code transferId} is the new transfer, or for a refund the original one; it
   * is null for a deposit, capture or reversal. {@code fee} is null when none was charged.
   */
  record Completed(
      UUID entryId, UUID transferId, UUID fromAccountId, UUID toAccountId, Money amount, Fee fee)
      implements MoneyResult {

    public Completed(
        UUID entryId, UUID transferId, UUID fromAccountId, UUID toAccountId, Money amount) {
      this(entryId, transferId, fromAccountId, toAccountId, amount, null);
    }
  }

  /** What the sender paid on top of a transfer, in an entry of its own. */
  record Fee(UUID entryId, Money amount) {}

  /**
   * A hold was created (ACTIVE) or RELEASED. No money moved, so there is no entry. A capture moves
   * money and is {@link Completed}. The status is the one this operation produced: replaying a
   * creation says ACTIVE even if the hold has finished since.
   */
  record HoldChanged(
      UUID holdId,
      HoldStatus status,
      UUID payerAccountId,
      UUID payeeAccountId,
      Money amount,
      Instant expiresAt)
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
    /** The entry is itself a reversal, or a refund. */
    ENTRY_NOT_REVERSIBLE,
    /** An account that would give the money back no longer has it. */
    REVERSAL_INSUFFICIENT_FUNDS,
    /** The caller owns an account in the entry. Someone else has to decide. */
    OWN_ENTRY_REVERSAL,
    /** The payer already has as many active holds for this payee as are allowed. */
    TOO_MANY_HOLDS,
    /** No such hold, or the caller may not finish it: the two look the same. */
    HOLD_NOT_FOUND,
    /** Already captured or released. */
    HOLD_NOT_ACTIVE,
    /** Past its deadline, whether or not the money has been given back yet. */
    HOLD_EXPIRED,
    CAPTURE_EXCEEDS_HOLD,
    /** No such transfer, or the caller did not receive it: the two look the same. */
    TRANSFER_NOT_FOUND,
    /** With earlier refunds, this would return more than was sent. */
    REFUND_EXCEEDS_TRANSFER,
    /** A transfer that was refunded, even partly, cannot be reversed. */
    ALREADY_REFUNDED,
    /** The key was already used for a different request. Never stored. */
    IDEMPOTENCY_KEY_REUSED
  }
}
