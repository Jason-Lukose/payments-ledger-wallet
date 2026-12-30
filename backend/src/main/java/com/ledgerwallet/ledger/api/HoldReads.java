package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.api.HoldWithHistory.HoldEvent;
import com.ledgerwallet.ledger.domain.HoldStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads holds as one of their two sides sees them. An overdue hold is EXPIRED, as capture would
 * say, even before the job has marked it.
 *
 * <p>The list is ordered by id. Ids start with the time, and one is only given out while both
 * balance rows are locked (see {@code HoldService.createLocked}). So on one account a hold with a
 * higher id was also committed later, whoever the payer was, and nothing new appears below a
 * position that was already read. Unlike the activity's order, this relies on the database server's
 * clock: if it is set back, a new hold can land among older ones, and a client that is already past
 * that point misses it until it starts again. A hold is never repeated, because each page begins
 * below the last.
 */
@Component
class HoldReads {

  // One moment for the whole statement, so a hold cannot pass the filter as ACTIVE and then be
  // shown as EXPIRED.
  private static final String STATUS =
      "CASE WHEN status = 'ACTIVE' AND expires_at <= statement_timestamp()"
          + " THEN 'EXPIRED' ELSE status END";

  /** Follow with FROM, the holds to read, and then {@link #SIDES}. */
  private static final String DETAILS =
      """
      SELECT h.id, h.amount_minor, h.captured_minor, h.currency, h.created_at, h.expires_at,
             %s AS shown_status,
             payer.owner_id = :caller AS paying,
             other.username, other.display_name
      """
          .formatted(STATUS);

  private static final String SIDES =
      """
      h
        JOIN accounts payer ON payer.id = h.payer_account_id
        JOIN accounts payee ON payee.id = h.payee_account_id
        LEFT JOIN profiles other ON other.subject =
          CASE WHEN payer.owner_id = :caller THEN payee.owner_id ELSE payer.owner_id END
      """;

  // The newest of the account's holds as payer and as payee, each from its own index. Nobody can
  // hold money for themselves, so no hold is in both.
  static final String PAGE =
      DETAILS
          + "FROM (("
          + newest("payer_account_id")
          + ") UNION ALL ("
          + newest("payee_account_id")
          + ") ORDER BY id DESC LIMIT :limit) "
          + SIDES
          + "ORDER BY h.id DESC";

  private static final UUID ABOVE_EVERY_ID = new UUID(-1, -1);

  private final JdbcClient jdbc;

  HoldReads(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  // The account is a list of one for the reason given in ActivityReads: with a plain =, PostgreSQL
  // may walk back through everyone's holds.
  // A filtered page may still read all of this one account's holds, if few of them match.
  private static String newest(String accountColumn) {
    return """
    SELECT * FROM holds
     WHERE %1$s = ANY (ARRAY[:account])
       AND id < :before
       AND (CAST(:status AS text) IS NULL OR %2$s = :status)
     ORDER BY %1$s DESC, id DESC
     LIMIT :limit
    """
        .formatted(accountColumn, STATUS);
  }

  /** Empty both when it does not exist and when the caller is on neither side. */
  Optional<HoldWithHistory> hold(UUID callerId, UUID holdId) {
    return jdbc.sql(
            DETAILS
                + """
                , h.finished_at,
                (SELECT e.created_at FROM journal_entries e
                  WHERE e.reverses_entry_id = h.capture_entry_id) AS reversed_at
                FROM holds
                """
                + SIDES
                + "WHERE h.id = :hold AND :caller IN (payer.owner_id, payee.owner_id)")
        .param("hold", holdId)
        .param("caller", callerId)
        .query((row, n) -> {
          HoldDetails hold = details(row);
          return HoldWithHistory.of(hold, history(hold, row));
        })
        .optional();
  }

  private static List<HoldEvent> history(HoldDetails hold, ResultSet row) throws SQLException {
    List<HoldEvent> events = new ArrayList<>();
    events.add(new HoldEvent(HoldEvent.Type.CREATED, hold.amountMinor(), hold.createdAt()));
    switch (hold.status()) {
      case ACTIVE -> {}
      case CAPTURED -> {
        events.add(
            new HoldEvent(HoldEvent.Type.CAPTURED, hold.capturedMinor(), time(row, "finished_at")));
        if (row.getObject("reversed_at") != null) {
          events.add(
              new HoldEvent(
                  HoldEvent.Type.REVERSED, hold.capturedMinor(), time(row, "reversed_at")));
        }
      }
      case RELEASED ->
          events.add(
              new HoldEvent(HoldEvent.Type.RELEASED, hold.amountMinor(), time(row, "finished_at")));
      // The deadline, and not finished_at. That is when the job got to it, and is still missing
      // before then.
      case EXPIRED ->
          events.add(new HoldEvent(HoldEvent.Type.EXPIRED, hold.amountMinor(), hold.expiresAt()));
    }
    return events;
  }

  /**
   * One page of the holds of the caller's {@code wallet}. {@code status} is null for all of them,
   * and {@code cursor} for the first page. Empty if the cursor is not one of the caller's holds.
   */
  Optional<HoldPage> page(
      UUID callerId, UUID wallet, @Nullable HoldStatus status, @Nullable UUID cursor, int limit) {
    // Its status does not matter: a hold that no longer matches the filter still marks a position.
    if (cursor != null && hold(callerId, cursor).isEmpty()) {
      return Optional.empty();
    }
    List<HoldDetails> items =
        jdbc.sql(PAGE)
            .param("caller", callerId)
            .param("account", wallet)
            .param("before", cursor == null ? ABOVE_EVERY_ID : cursor)
            .param("status", status == null ? null : status.name())
            .param("limit", limit + 1) // one more, to know whether there is another page
            .query((row, n) -> details(row))
            .list();
    if (items.size() <= limit) {
      return Optional.of(new HoldPage(items, null));
    }
    List<HoldDetails> page = items.subList(0, limit);
    return Optional.of(new HoldPage(page, page.getLast().holdId().toString()));
  }

  private static HoldDetails details(ResultSet row) throws SQLException {
    return new HoldDetails(
        row.getObject("id", UUID.class),
        row.getBoolean("paying") ? HoldDetails.Role.PAYER : HoldDetails.Role.PAYEE,
        HoldStatus.valueOf(row.getString("shown_status")),
        Person.from(row),
        row.getLong("amount_minor"),
        row.getObject("captured_minor", Long.class),
        row.getString("currency"),
        time(row, "created_at"),
        time(row, "expires_at"));
  }

  private static Instant time(ResultSet row, String column) throws SQLException {
    return row.getObject(column, OffsetDateTime.class).toInstant();
  }
}
