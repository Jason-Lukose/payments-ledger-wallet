package com.ledgerwallet.ledger.profile;

import java.util.UUID;

/** A user as the ledger knows them, with their wallet. Only that user ever sees the account id. */
public record Profile(String username, String displayName, UUID accountId, String currency) {
  /** Without the names, which must not be logged. */
  @Override
  public String toString() {
    return "Profile[accountId=" + accountId + "]";
  }
}
