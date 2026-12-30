package com.ledgerwallet.ledger.support;

import java.util.Locale;
import java.util.UUID;

/**
 * The people in {@code keycloak/ledger-realm.json}. The ids are the {@code sub} of their tokens.
 */
public enum DemoUser {
  ALICE("a11ce000-0000-4000-8000-000000000001", "Alice Example"),
  BOB("b0b00000-0000-4000-8000-000000000002", "Bob Example"),
  /** The only one with the {@code operator} role. */
  OLIVIA("0114a000-0000-4000-8000-000000000003", "Olivia Example");

  private final UUID id;
  private final String displayName;

  DemoUser(String id, String displayName) {
    this.id = UUID.fromString(id);
    this.displayName = displayName;
  }

  public UUID id() {
    return id;
  }

  public String username() {
    return name().toLowerCase(Locale.ROOT);
  }

  public String displayName() {
    return displayName;
  }

  /** The variable that the realm file reads this user's password from. */
  public String passwordVariable() {
    return "DEMO_" + name() + "_PASSWORD";
  }
}
