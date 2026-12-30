package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.HoldStatus;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads one account, transfer or hold. Each is empty both when it does not exist and when it is not
 * the caller's.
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

  /** An overdue hold is EXPIRED, as capture would say, even before the job has marked it. */
  Optional<HoldDetails> hold(UUID callerId, UUID holdId) {
    return jdbc.sql(
            """
            SELECT h.id, h.amount_minor, h.captured_minor, h.currency, h.created_at, h.expires_at,
                   CASE WHEN h.status = 'ACTIVE' AND h.expires_at <= clock_timestamp()
                        THEN 'EXPIRED' ELSE h.status END AS status,
                   payer.owner_id = :caller AS paying,
                   other.username, other.display_name
              FROM holds h
              JOIN accounts payer ON payer.id = h.payer_account_id
              JOIN accounts payee ON payee.id = h.payee_account_id
              LEFT JOIN profiles other ON other.subject =
                CASE WHEN payer.owner_id = :caller THEN payee.owner_id ELSE payer.owner_id END
             WHERE h.id = :hold AND :caller IN (payer.owner_id, payee.owner_id)
            """)
        .param("hold", holdId)
        .param("caller", callerId)
        .query((row, n) ->
            new HoldDetails(
                row.getObject("id", UUID.class),
                row.getBoolean("paying") ? HoldDetails.Role.PAYER : HoldDetails.Role.PAYEE,
                HoldStatus.valueOf(row.getString("status")),
                Person.from(row),
                row.getLong("amount_minor"),
                row.getObject("captured_minor", Long.class),
                row.getString("currency"),
                row.getObject("created_at", OffsetDateTime.class).toInstant(),
                row.getObject("expires_at", OffsetDateTime.class).toInstant()))
        .optional();
  }
}
