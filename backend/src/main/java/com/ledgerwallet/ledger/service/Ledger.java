package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.domain.Posting;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The only code that locks and changes balances, including held money, and writes the journal.
 * Every method must run inside the caller's transaction, so that a failure at any step rolls back
 * all of it.
 */
@Component
class Ledger {

  /** A balance row this transaction holds a lock on. {@code ownerId} is null on system accounts. */
  record LockedAccount(UUID id, UUID ownerId, Money balance, Money held) {

    /** What the owner can spend. Every funds check uses this, so held money is not spent twice. */
    Money available() {
      return balance.minus(held);
    }
  }

  private final JdbcClient jdbc;

  Ledger(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Locks the balance rows of these accounts until the transaction ends. Unknown ids are simply
   * missing from the result. All money code locks through this method: taking the locks in one
   * order (PostgreSQL's uuid order) is what stops two transfers from deadlocking each other.
   *
   * <p>Ask for every account at once. A later call for further accounts would break the order.
   * Asking again for accounts already locked is harmless: {@link #post} does so, which keeps it
   * safe even if a caller forgot to lock.
   */
  Map<UUID, LockedAccount> lock(Collection<UUID> accountIds) {
    requireTransaction();
    // FOR UPDATE OF b: lock only the balance rows. The accounts table is append-only.
    return jdbc
        .sql(
            """
            SELECT b.account_id, a.owner_id, b.balance_minor, b.held_minor, b.currency
              FROM account_balances b
              JOIN accounts a ON a.id = b.account_id
             WHERE b.account_id IN (:ids)
             ORDER BY b.account_id
               FOR UPDATE OF b
            """)
        .param("ids", accountIds)
        .query((row, n) ->
            new LockedAccount(
                row.getObject("account_id", UUID.class),
                row.getObject("owner_id", UUID.class),
                new Money(row.getLong("balance_minor"), row.getString("currency")),
                new Money(row.getLong("held_minor"), row.getString("currency"))))
        .list()
        .stream()
        .collect(Collectors.toMap(LockedAccount::id, Function.identity()));
  }

  /** Writes the entry and its postings, applies them to the balances, and returns the entry id. */
  UUID post(JournalEntry entry) {
    Map<UUID, Money> changes = entry.netByAccount();
    Map<UUID, LockedAccount> accounts = lock(changes.keySet());

    // Before writing anything: every account must exist, and no new balance may overflow.
    changes.forEach((accountId, change) -> {
      LockedAccount account = accounts.get(accountId);
      if (account == null) {
        throw new IllegalStateException("entry names an account that does not exist");
      }
      account.balance().plus(change); // throws ArithmeticException on overflow
    });

    UUID entryId =
        jdbc.sql(
                """
                INSERT INTO journal_entries (type, currency, reverses_entry_id)
                VALUES (:type, :currency, :reverses)
                RETURNING id
                """)
            .param("type", entry.type().name())
            .param("currency", entry.currency())
            .param("reverses", entry.reversesEntryId())
            .query(UUID.class)
            .single();

    for (Posting posting : entry.postings()) {
      jdbc.sql(
              """
              INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)
              VALUES (:entry, :account, :direction, :amount, :currency)
              """)
          .param("entry", entryId)
          .param("account", posting.accountId())
          .param("direction", posting.direction().name())
          .param("amount", posting.amount().minorUnits())
          .param("currency", posting.amount().currency())
          .update();
    }

    changes.forEach((accountId, change) ->
        jdbc.sql(
                """
                UPDATE account_balances
                   SET balance_minor = balance_minor + :change, updated_at = now()
                 WHERE account_id = :account
                """)
            .param("change", change.minorUnits())
            .param("account", accountId)
            .update());

    return entryId;
  }

  /** Reserves money in an account that is already locked. It stays in the balance. */
  void reserve(UUID accountId, Money amount) {
    changeHeld(accountId, amount);
  }

  /**
   * Makes reserved money available again. A capture must do this before it posts its entry:
   * PostgreSQL checks after each statement that no more is held than the account has.
   */
  void unreserve(UUID accountId, Money amount) {
    changeHeld(accountId, amount.negated());
  }

  private void changeHeld(UUID accountId, Money change) {
    requireTransaction();
    jdbc.sql(
            """
            UPDATE account_balances
               SET held_minor = held_minor + :change, updated_at = now()
             WHERE account_id = :account
            """)
        .param("change", change.minorUnits())
        .param("account", accountId)
        .update();
  }

  /**
   * Ask only after locking the entry's accounts. A simultaneous reversal needs the same locks, so
   * it has committed by then, and under READ COMMITTED this new statement sees it.
   */
  boolean isReversed(UUID entryId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM journal_entries WHERE reverses_entry_id = :entry)")
        .param("entry", entryId)
        .query(Boolean.class)
        .single();
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("ledger writes need a surrounding transaction");
    }
  }
}
