package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.api.TransferDetails.TransferEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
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

  // One statement, with a row for each event, so the totals always agree with the history.
  Optional<TransferDetails> transfer(UUID callerId, UUID transferId) {
    return jdbc.sql(
            """
            SELECT t.id, t.amount_minor, t.currency, t.created_at,
                   sender.owner_id = :caller AS sent,
                   other.username, other.display_name,
                   (SELECT p.amount_minor
                      FROM transfer_fees f JOIN postings p ON p.entry_id = f.entry_id
                     WHERE f.transfer_id = t.id AND p.account_id = t.from_account_id) AS fee_minor,
                   event.type AS event_type, event.amount_minor AS event_minor,
                   event.created_at AS event_at
              FROM transfers t
              JOIN accounts sender ON sender.id = t.from_account_id
              JOIN accounts recipient ON recipient.id = t.to_account_id
              LEFT JOIN profiles other ON other.subject =
                CASE WHEN sender.owner_id = :caller THEN recipient.owner_id ELSE sender.owner_id END
             CROSS JOIN LATERAL (
                   SELECT 'SENT' AS type, t.amount_minor, t.created_at, t.id
                   UNION ALL
                   SELECT 'REFUNDED', r.amount_minor, r.created_at, r.id
                     FROM refunds r WHERE r.transfer_id = t.id
                   UNION ALL
                   SELECT 'REVERSED', t.amount_minor, e.created_at, e.id
                     FROM journal_entries e WHERE e.reverses_entry_id = t.entry_id) event
             WHERE t.id = :transfer AND :caller IN (sender.owner_id, recipient.owner_id)
             ORDER BY event.type <> 'SENT', event.created_at, event.id
            """)
        .param("transfer", transferId)
        .param("caller", callerId)
        .query(LedgerReads::details);
  }

  private static Optional<TransferDetails> details(ResultSet rows) throws SQLException {
    if (!rows.next()) {
      return Optional.empty();
    }
    boolean sent = rows.getBoolean("sent");
    UUID id = rows.getObject("id", UUID.class);
    Person counterparty = Person.from(rows);
    long amount = rows.getLong("amount_minor");
    Long fee = sent ? rows.getLong("fee_minor") : null; // no fee reads as 0
    String currency = rows.getString("currency");
    Instant createdAt = time(rows, "created_at");

    List<TransferEvent> history = new ArrayList<>();
    long refunded = 0;
    boolean reversed = false;
    do {
      TransferEvent event =
          new TransferEvent(
              TransferEvent.Type.valueOf(rows.getString("event_type")),
              rows.getLong("event_minor"),
              time(rows, "event_at"));
      history.add(event);
      switch (event.type()) {
        case SENT -> {}
        case REFUNDED -> refunded = Math.addExact(refunded, event.amountMinor());
        case REVERSED -> reversed = true;
      }
    } while (rows.next());

    return Optional.of(
        new TransferDetails(
            id,
            sent ? TransferDetails.Direction.SENT : TransferDetails.Direction.RECEIVED,
            counterparty,
            amount,
            fee,
            refunded,
            reversed,
            currency,
            createdAt,
            history));
  }

  private static Instant time(ResultSet row, String column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }
}
