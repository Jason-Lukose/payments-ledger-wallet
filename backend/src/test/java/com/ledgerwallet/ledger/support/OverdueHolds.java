package com.ledgerwallet.ledger.support;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/** Makes a hold overdue without waiting, so that no test depends on how fast it runs. */
public final class OverdueHolds {

  private OverdueHolds() {}

  /**
   * Moves the hold 30 days into the past. Only a superuser can switch off the triggers that forbid
   * this. They stay off on this connection, so use it for nothing else.
   */
  public static void backdate(Connection superuser, UUID hold) throws SQLException {
    try (Statement triggersOff = superuser.createStatement();
        PreparedStatement backdate =
            superuser.prepareStatement(
                "UPDATE holds SET created_at = created_at - interval '30 days',"
                    + " expires_at = expires_at - interval '30 days' WHERE id = ?")) {
      triggersOff.execute("SET session_replication_role = replica");
      backdate.setObject(1, hold);
      if (backdate.executeUpdate() != 1) {
        throw new IllegalArgumentException("no such hold: " + hold);
      }
    }
  }
}
