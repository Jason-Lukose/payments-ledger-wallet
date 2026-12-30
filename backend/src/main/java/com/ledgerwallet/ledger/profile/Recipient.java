package com.ledgerwallet.ledger.profile;

/** What a sender may see of someone else. */
public record Recipient(String username, String displayName) {
  /** Names must not be logged. */
  @Override
  public String toString() {
    return "Recipient[hidden]";
  }
}
