package com.ledgerwallet.ledger.domain;

/** A hold starts ACTIVE and finishes once, in one of the other states. */
public enum HoldStatus {
  ACTIVE,
  CAPTURED,
  RELEASED,
  EXPIRED
}
