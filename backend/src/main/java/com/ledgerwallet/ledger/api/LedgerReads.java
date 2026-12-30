package com.ledgerwallet.ledger.api;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads one account or transfer. Each is empty both when it does not exist and when it is not the
 * caller's.
 */
@Component
class LedgerReads {

  private final JdbcClient jdbc;

  LedgerReads(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  // One row of one statement, so the three amounts always agree.
  Optional<AccountBalance> balance(UUID callerId, UUID accountId) {
    return jdbc.sql(
            """
            SELECT b.account_id, b.balance_minor, b.held_minor,
                   b.balance_minor - b.held_minor AS available_minor, b.currency
              FROM account_balances b
              JOIN accounts a ON a.id = b.account_id
             WHERE a.id = :account AND a.owner_id = :caller
            """)
        .param("account", accountId)
        .param("caller", callerId)
        .query((row, n) ->
            new AccountBalance(
                row.getObject("account_id", UUID.class),
                row.getLong("balance_minor"),
                row.getLong("held_minor"),
                row.getLong("available_minor"),
                row.getString("currency")))
        .optional();
  }

  Optional<TransferDetails> transfer(UUID callerId, UUID transferId) {
    return jdbc.sql(
            """
            SELECT t.id, t.amount_minor, t.currency, t.created_at,
                   sender.owner_id = :caller AS sent,
                   other.username, other.display_name,
                   (SELECT coalesce(sum(r.amount_minor), 0)
                      FROM refunds r WHERE r.transfer_id = t.id) AS refunded_minor,
                   EXISTS (SELECT 1 FROM journal_entries e
                            WHERE e.reverses_entry_id = t.entry_id) AS reversed,
                   (SELECT p.amount_minor
                      FROM transfer_fees f JOIN postings p ON p.entry_id = f.entry_id
                     WHERE f.transfer_id = t.id AND p.account_id = t.from_account_id) AS fee_minor
              FROM transfers t
              JOIN accounts sender ON sender.id = t.from_account_id
              JOIN accounts recipient ON recipient.id = t.to_account_id
              LEFT JOIN profiles other ON other.subject =
                CASE WHEN sender.owner_id = :caller THEN recipient.owner_id ELSE sender.owner_id END
             WHERE t.id = :transfer AND :caller IN (sender.owner_id, recipient.owner_id)
            """)
        .param("transfer", transferId)
        .param("caller", callerId)
        .query((row, n) -> {
          boolean sent = row.getBoolean("sent");
          return new TransferDetails(
              row.getObject("id", UUID.class),
              sent ? TransferDetails.Direction.SENT : TransferDetails.Direction.RECEIVED,
              Person.from(row),
              row.getLong("amount_minor"),
              sent ? row.getLong("fee_minor") : null, // no fee reads as 0
              row.getLong("refunded_minor"),
              row.getBoolean("reversed"),
              row.getString("currency"),
              row.getObject("created_at", OffsetDateTime.class).toInstant());
        })
        .optional();
  }
}
