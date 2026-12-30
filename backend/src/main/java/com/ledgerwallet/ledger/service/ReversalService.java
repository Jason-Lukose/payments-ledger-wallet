package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Direction;
import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.domain.Posting;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Corrects a mistake by posting the opposite of a deposit or transfer: the full amount, once per
 * entry. The original rows are never changed. A reversal cannot itself be reversed.
 *
 * <p><b>There is no permission check here:</b> any caller can reverse any entry. Nothing exposes
 * this service yet. Milestone 2 must restrict it to an operator role before it does.
 */
@Service
public class ReversalService {

  private final JdbcClient jdbc;
  private final Ledger ledger;
  private final IdempotentExecutor executor;

  ReversalService(JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.executor = executor;
  }

  public MoneyResult reverse(ReversalCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "REVERSAL",
        List.of(command.callerId().toString(), command.entryId().toString()),
        () -> reverseLocked(command.entryId()));
  }

  private MoneyResult reverseLocked(UUID entryId) {
    // Reading before locking is safe: a posted entry and its postings never change.
    List<Posting> postings = postingsOf(entryId);
    if (postings.isEmpty()) {
      return new Rejected(Code.ENTRY_NOT_FOUND);
    }
    Map<UUID, LockedAccount> accounts =
        ledger.lock(postings.stream().map(Posting::accountId).toList());

    EntryType type = typeOf(entryId);
    if (type == EntryType.REVERSAL) {
      return new Rejected(Code.ENTRY_NOT_REVERSIBLE);
    }
    // Must come after the lock. A simultaneous reversal of this entry needs the same locks, so it
    // has committed by now, and under READ COMMITTED this new statement sees it.
    if (isReversed(entryId)) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    Money amount = postings.getFirst().amount();
    JournalEntry original = new JournalEntry(type, amount.currency(), postings, null);
    JournalEntry reversal = JournalEntry.reversalOf(entryId, original);
    // Only customer accounts (those with an owner) must stay at zero or above.
    boolean someoneIsShort =
        reversal.netByAccount().entrySet().stream()
            .anyMatch(change -> {
              LockedAccount account = accounts.get(change.getKey());
              return account.ownerId() != null
                  && account.balance().plus(change.getValue()).isNegative();
            });
    if (someoneIsShort) {
      return new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS);
    }

    UUID reversalId = ledger.post(reversal);
    return new Completed(
        reversalId,
        null,
        accountOn(reversal, Direction.DEBIT),
        accountOn(reversal, Direction.CREDIT),
        amount);
  }

  private List<Posting> postingsOf(UUID entryId) {
    return jdbc.sql(
            """
            SELECT account_id, direction, amount_minor, currency
              FROM postings
             WHERE entry_id = :entry
             ORDER BY id
            """)
        .param("entry", entryId)
        .query((row, n) ->
            new Posting(
                row.getObject("account_id", UUID.class),
                Direction.valueOf(row.getString("direction")),
                new Money(row.getLong("amount_minor"), row.getString("currency"))))
        .list();
  }

  private EntryType typeOf(UUID entryId) {
    return EntryType.valueOf(
        jdbc.sql("SELECT type FROM journal_entries WHERE id = :entry")
            .param("entry", entryId)
            .query(String.class)
            .single());
  }

  private boolean isReversed(UUID entryId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM journal_entries WHERE reverses_entry_id = :entry)")
        .param("entry", entryId)
        .query(Boolean.class)
        .single();
  }

  // A deposit or transfer has one debit and one credit, and so does its reversal.
  private static UUID accountOn(JournalEntry entry, Direction direction) {
    return entry.postings().stream()
        .filter(posting -> posting.direction() == direction)
        .findFirst()
        .orElseThrow()
        .accountId();
  }
}
