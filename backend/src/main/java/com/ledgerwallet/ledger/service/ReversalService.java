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
 * Corrects a mistake by posting the opposite of an entry: the full amount, once per entry. The
 * original rows are never changed. A reversal or refund cannot be reversed, nor can a transfer that
 * was refunded, even partly: together they could return more than was sent.
 *
 * <p>A transfer and its fee are two entries, reversed separately. Reversing a capture leaves the
 * hold CAPTURED: the capture did happen, and the money goes back as ordinary available balance.
 *
 * <p>Nobody can reverse an entry of their own account, or an operator could pay someone and take
 * the money back. <b>Nothing here checks that the caller is an operator.</b> The API does, with the
 * rule for {@code /v1/entries/**} in {@code SecurityConfiguration}.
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
        () -> reverseLocked(command.callerId(), command.entryId()));
  }

  private MoneyResult reverseLocked(UUID callerId, UUID entryId) {
    // Reading before locking is safe: a posted entry and its postings never change.
    List<Posting> postings = postingsOf(entryId);
    if (postings.isEmpty()) {
      return new Rejected(Code.ENTRY_NOT_FOUND);
    }
    Map<UUID, LockedAccount> accounts =
        ledger.lock(postings.stream().map(Posting::accountId).toList());

    if (accounts.values().stream().anyMatch(account -> callerId.equals(account.ownerId()))) {
      return new Rejected(Code.OWN_ENTRY_REVERSAL);
    }
    EntryType type = typeOf(entryId);
    if (!type.isReversible()) {
      return new Rejected(Code.ENTRY_NOT_REVERSIBLE);
    }
    // Both checks must come after the lock. A simultaneous reversal or refund needs the same locks,
    // so it has committed by now, and under READ COMMITTED these new statements see it.
    if (ledger.isReversed(entryId)) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    if (isRefunded(entryId)) {
      return new Rejected(Code.ALREADY_REFUNDED);
    }
    Money amount = postings.getFirst().amount();
    JournalEntry original = new JournalEntry(type, amount.currency(), postings, null);
    JournalEntry reversal = JournalEntry.reversalOf(entryId, original);
    // Only customer accounts (those with an owner) are checked. TEST_FUNDING may go negative, and
    // FEE_INCOME still has every fee that was not reversed.
    boolean someoneIsShort =
        reversal.netByAccount().entrySet().stream()
            .anyMatch(change -> {
              LockedAccount account = accounts.get(change.getKey());
              return account.ownerId() != null
                  && account.available().plus(change.getValue()).isNegative();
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

  private boolean isRefunded(UUID entryId) {
    return jdbc.sql(
            """
            SELECT EXISTS (
              SELECT 1 FROM refunds r JOIN transfers t ON t.id = r.transfer_id
               WHERE t.entry_id = :entry)
            """)
        .param("entry", entryId)
        .query(Boolean.class)
        .single();
  }

  // Every kind of entry has one debit and one credit, and so does its reversal.
  private static UUID accountOn(JournalEntry entry, Direction direction) {
    return entry.postings().stream()
        .filter(posting -> posting.direction() == direction)
        .findFirst()
        .orElseThrow()
        .accountId();
  }
}
