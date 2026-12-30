package com.ledgerwallet.ledger.domain;

public enum EntryType {
  DEPOSIT,
  TRANSFER,
  REVERSAL,
  /** The payee takes money that a hold had reserved. */
  CAPTURE,
  /** The recipient of a transfer sends some or all of it back. */
  REFUND,
  /** The charge for a transfer, posted beside it. */
  FEE;

  /**
   * Undoing a refund would leave its row in {@code refunds}, counting money that was no longer
   * returned.
   */
  public boolean isReversible() {
    return this != REVERSAL && this != REFUND;
  }
}
