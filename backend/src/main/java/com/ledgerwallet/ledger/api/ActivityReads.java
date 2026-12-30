package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.EntryType;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads an account's history, newest first. The caller must own the account; {@link
 * AccountController} checks that first.
 *
 * <p>Pages neither skip nor repeat an item while money is moving. A posting is written while its
 * account's balance row is locked (see {@code Ledger.post}), so on one account a posting with a
 * higher id was also committed later. Nothing new can therefore appear below a position that was
 * already read.
 */
@Component
class ActivityReads {

  // The page is chosen first, on its own, from the index on (account_id, id). The account is a list
  // of one on purpose. With a plain account_id = ..., PostgreSQL sees that only the id decides the
  // order, and may walk back through the postings of every account instead. For an account that has
  // been quiet, that means reading everything that happened since. The list hides this, and unlike
  // a comparison of pairs it lets PostgreSQL estimate how long the account's history is. Without
  // that estimate it sometimes read and sorted the whole history for one page.
  //
  // Each join then finds at most one row per posting, by a unique key. The other side is the
  // entry's only other posting: every entry has one debit and one credit. A reversal shows the ids
  // of what it reversed.
  private static final String QUERY =
      """
      SELECT e.id AS entry_id, e.type, e.created_at, page.currency,
             CASE page.direction WHEN 'CREDIT' THEN page.amount_minor
                                 ELSE -page.amount_minor END AS signed_minor,
             person.username, person.display_name,
             coalesce(t.id, r.transfer_id, f.transfer_id) AS transfer_id, h.id AS hold_id
        FROM (SELECT * FROM postings
               WHERE account_id = ANY (ARRAY[:account]) AND id < :before %s
               ORDER BY account_id DESC, id DESC
               LIMIT :limit) page
        JOIN journal_entries e ON e.id = page.entry_id
        JOIN postings other ON other.entry_id = e.id AND other.account_id <> page.account_id
        JOIN accounts a ON a.id = other.account_id
        LEFT JOIN profiles person ON person.subject = a.owner_id
        LEFT JOIN transfers t ON t.entry_id = coalesce(e.reverses_entry_id, e.id)
        LEFT JOIN refunds r ON r.entry_id = e.id
        LEFT JOIN transfer_fees f ON f.entry_id = coalesce(e.reverses_entry_id, e.id)
        LEFT JOIN holds h ON h.capture_entry_id = coalesce(e.reverses_entry_id, e.id)
       ORDER BY page.id DESC
      """;

  static final String PAGE = QUERY.formatted("");

  // Inside the page, so that the limit counts only what matches. The type is looked up for one
  // posting at a time, while walking back through this account's. With a join, PostgreSQL read
  // every
  // entry in the ledger when the type was rare. This way a rare type costs at most a walk through
  // all of this one account's postings.
  static final String FILTERED_PAGE =
      QUERY.formatted(
          "AND (SELECT type FROM journal_entries WHERE id = postings.entry_id) IN (:types)");

  private final JdbcClient jdbc;

  ActivityReads(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * {@code types} is empty for all of them, and {@code cursor} is null for the first page. Empty if
   * the cursor is not from this account's history. Its type does not matter: it only marks a
   * position.
   */
  Optional<Activity> page(UUID accountId, Set<EntryType> types, @Nullable UUID cursor, int limit) {
    // An id that is never reached, instead of a second query without the condition.
    Optional<Long> before =
        cursor == null ? Optional.of(Long.MAX_VALUE) : positionOf(accountId, cursor);
    return before.map(position -> read(accountId, types, position, limit));
  }

  // The cursor is the entry id of the last item, which the client has anyway. The posting id would
  // do too, but it counts every posting in the ledger and so gives away how busy it is.
  private Optional<Long> positionOf(UUID accountId, UUID entryId) {
    return jdbc.sql("SELECT id FROM postings WHERE entry_id = :entry AND account_id = :account")
        .param("entry", entryId)
        .param("account", accountId)
        .query(Long.class)
        .optional();
  }

  private Activity read(UUID accountId, Set<EntryType> types, long before, int limit) {
    List<Activity.ActivityItem> items =
        jdbc.sql(types.isEmpty() ? PAGE : FILTERED_PAGE)
            .param("account", accountId)
            .param("before", before)
            .param("types", types.stream().map(EntryType::name).toList())
            .param("limit", limit + 1) // one more, to know whether there is another page
            .query((row, n) ->
                new Activity.ActivityItem(
                    row.getObject("entry_id", UUID.class),
                    EntryType.valueOf(row.getString("type")),
                    row.getLong("signed_minor"),
                    row.getString("currency"),
                    row.getObject("created_at", OffsetDateTime.class).toInstant(),
                    Person.from(row),
                    row.getObject("transfer_id", UUID.class),
                    row.getObject("hold_id", UUID.class)))
            .list();
    if (items.size() <= limit) {
      return new Activity(items, null);
    }
    List<Activity.ActivityItem> page = items.subList(0, limit);
    return new Activity(page, page.getLast().entryId().toString());
  }
}
