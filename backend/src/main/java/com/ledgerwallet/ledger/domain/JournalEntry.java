package com.ledgerwallet.ledger.domain;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A balanced set of postings in one currency. {@code reversesEntryId} is null except on a REVERSAL.
 */
public record JournalEntry(
    EntryType type, String currency, List<Posting> postings, UUID reversesEntryId) {

  // PostgreSQL sorts uuid as unsigned bytes; UUID.compareTo is signed and would lock out of order.
  private static final Comparator<UUID> POSTGRES_UUID_ORDER =
      (a, b) -> {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0
            ? high
            : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
      };

  public JournalEntry {
    if (type == null || postings == null || postings.stream().anyMatch(p -> p == null)) {
      throw new IllegalArgumentException("an entry needs a type and postings");
    }
    if ((type == EntryType.REVERSAL) != (reversesEntryId != null)) {
      throw new IllegalArgumentException(
          "a reversal, and only a reversal, names an entry: " + type);
    }
    postings = List.copyOf(postings);
    if (postings.size() < 2) {
      throw new IllegalArgumentException("an entry needs at least two postings");
    }
    long debits = 0;
    long credits = 0;
    for (Posting posting : postings) {
      if (!posting.amount().currency().equals(currency)) {
        throw new IllegalArgumentException("every posting must be in " + currency);
      }
      if (posting.direction() == Direction.DEBIT) {
        debits = Math.addExact(debits, posting.amount().minorUnits());
      } else {
        credits = Math.addExact(credits, posting.amount().minorUnits());
      }
    }
    if (debits != credits) {
      throw new IllegalArgumentException("unbalanced: debits " + debits + ", credits " + credits);
    }
  }

  /** Moves money by debiting {@code from} and crediting {@code to}. */
  public static JournalEntry move(EntryType type, UUID from, UUID to, Money amount) {
    Posting debit = new Posting(from, Direction.DEBIT, amount);
    Posting credit = new Posting(to, Direction.CREDIT, amount);
    return new JournalEntry(type, amount.currency(), List.of(debit, credit), null);
  }

  /** The entry that undoes {@code original}, which was posted as {@code originalId}. */
  public static JournalEntry reversalOf(UUID originalId, JournalEntry original) {
    if (original == null || original.type == EntryType.REVERSAL) {
      throw new IllegalArgumentException("only a deposit or transfer can be reversed");
    }
    List<Posting> flipped =
        original.postings.stream()
            .map(p -> new Posting(p.accountId(), p.direction().opposite(), p.amount()))
            .toList();
    return new JournalEntry(EntryType.REVERSAL, original.currency, flipped, originalId);
  }

  /** Net balance change per account, iterated in the order the balance rows must be locked. */
  public SortedMap<UUID, Money> netByAccount() {
    SortedMap<UUID, Money> net = new TreeMap<>(POSTGRES_UUID_ORDER);
    for (Posting posting : postings) {
      net.merge(posting.accountId(), posting.signedAmount(), Money::plus);
    }
    return Collections.unmodifiableSortedMap(net);
  }
}
