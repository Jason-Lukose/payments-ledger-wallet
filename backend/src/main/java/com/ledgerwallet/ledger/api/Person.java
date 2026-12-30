package com.ledgerwallet.ledger.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;

/** The other side of a payment. Their account id is never shown. */
record Person(String username, String displayName) {

  /**
   * Reads {@code username} and {@code display_name}. Null when the other side is one of the
   * ledger's own accounts, which has no profile.
   */
  static @Nullable Person from(ResultSet row) throws SQLException {
    String username = row.getString("username");
    return username == null ? null : new Person(username, row.getString("display_name"));
  }

  /** Names must not be logged. */
  @Override
  public String toString() {
    return "Person[hidden]";
  }
}
