package com.ledgerwallet.ledger.critical;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.TransferCommand;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the ledger should do, written from the rules in PLAN.md with plain maps. It shares only the
 * command and result types with production, never any logic.
 *
 * <p>PLAN.md does not say which code wins when a request breaks two rules at once. The order of the
 * checks below is the order the services document by behaviour, and is pinned here.
 */
final class LedgerModel {

  /** A customer account. Anything not listed here is unknown or a system account. */
  private record Account(UUID owner, String currency) {}

  /** A posted entry. {@code from} was debited and {@code to} credited. */
  record Entry(UUID id, boolean isReversal, UUID from, UUID to, Money amount) {}

  private record KeyOfCaller(UUID caller, String key) {}

  private record Stored(Object command, MoneyResult result) {}

  private final UUID funding;
  private final Map<UUID, Account> accounts = new HashMap<>();
  private final Map<UUID, Long> balances = new HashMap<>();
  private final Map<KeyOfCaller, Stored> keys = new HashMap<>();
  private final List<Entry> entries = new ArrayList<>();
  private final List<UUID> reversed = new ArrayList<>();
  private int transfers;

  LedgerModel(UUID funding) {
    this.funding = funding;
  }

  void open(UUID account, UUID owner, String currency) {
    accounts.put(account, new Account(owner, currency));
    balances.put(account, 0L);
  }

  /** Customer balances only. The funding account is shared, so it is checked after the run. */
  Map<UUID, Long> balances() {
    return balances;
  }

  long balance(UUID account) {
    return balances.getOrDefault(account, 0L);
  }

  List<Entry> entries() {
    return entries;
  }

  int transfers() {
    return transfers;
  }

  int storedKeys() {
    return keys.size();
  }

  /**
   * The result this command must have, applied to the model. The database chooses entry and
   * transfer ids, so for a new movement those two are copied from {@code actual}.
   */
  MoneyResult expect(Object command, MoneyResult actual) {
    KeyOfCaller key =
        switch (command) {
          case DepositCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case TransferCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case ReversalCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          default -> throw new IllegalArgumentException("not a command: " + command);
        };
    // Rule 4 and A4, A5: a key works once per caller. The same request gets the stored answer,
    // refusals included; a different request is turned away and the record stays as it was.
    Stored stored = keys.get(key);
    if (stored != null) {
      return stored.command().equals(command)
          ? stored.result()
          : new Rejected(Code.IDEMPOTENCY_KEY_REUSED);
    }
    MoneyResult result =
        switch (command) {
          case DepositCommand c -> deposit(c, actual);
          case TransferCommand c -> transfer(c, actual);
          case ReversalCommand c -> reversal(c, actual);
          default -> throw new IllegalArgumentException("not a command: " + command);
        };
    keys.put(key, new Stored(command, result));
    return result;
  }

  private MoneyResult deposit(DepositCommand c, MoneyResult actual) {
    Account account = accounts.get(c.accountId());
    if (c.amount().minorUnits() <= 0) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (account == null || !account.owner().equals(c.callerId())) {
      return new Rejected(Code.ACCOUNT_NOT_FOUND);
    }
    if (!account.currency().equals(c.amount().currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    // A3: deposits come from a funding account, and only US dollars have one.
    if (!c.amount().currency().equals("USD")) {
      return new Rejected(Code.UNSUPPORTED_CURRENCY);
    }
    return post(false, funding, c.accountId(), c.amount(), null, actual);
  }

  private MoneyResult transfer(TransferCommand c, MoneyResult actual) {
    Account from = accounts.get(c.fromAccountId());
    Account to = accounts.get(c.toAccountId());
    if (c.amount().minorUnits() <= 0) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (c.fromAccountId().equals(c.toAccountId())) {
      return new Rejected(Code.SAME_ACCOUNT);
    }
    if (from == null || !from.owner().equals(c.callerId()) || to == null) {
      return new Rejected(Code.ACCOUNT_NOT_FOUND);
    }
    // A2: no currency exchange.
    if (!from.currency().equals(c.amount().currency())
        || !to.currency().equals(c.amount().currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    // Rule 5: a customer balance cannot go below zero.
    if (balance(c.fromAccountId()) - c.amount().minorUnits() < 0) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }
    UUID transferId = actual instanceof Completed done ? done.transferId() : null;
    if (actual instanceof Completed && transferId == null) {
      throw new AssertionError("a transfer completed without a transfer id");
    }
    transfers++;
    return post(false, c.fromAccountId(), c.toAccountId(), c.amount(), transferId, actual);
  }

  // A7: full amount, once per entry, and a reversal cannot be reversed.
  private MoneyResult reversal(ReversalCommand c, MoneyResult actual) {
    Entry original =
        entries.stream().filter(e -> e.id().equals(c.entryId())).findFirst().orElse(null);
    if (original == null) {
      return new Rejected(Code.ENTRY_NOT_FOUND);
    }
    if (original.isReversal()) {
      return new Rejected(Code.ENTRY_NOT_REVERSIBLE);
    }
    if (reversed.contains(original.id())) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    // The money goes back from whoever received it. Funding may go negative, customers may not.
    UUID payer = original.to();
    if (accounts.containsKey(payer) && balance(payer) - original.amount().minorUnits() < 0) {
      return new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS);
    }
    reversed.add(original.id());
    return post(true, payer, original.from(), original.amount(), null, actual);
  }

  private MoneyResult post(
      boolean isReversal, UUID from, UUID to, Money amount, UUID transferId, MoneyResult actual) {
    // If the ledger refused what should have moved, the null id makes the comparison fail.
    UUID entryId = actual instanceof Completed done ? done.entryId() : null;
    if (entryId != null && entries.stream().anyMatch(e -> e.id().equals(entryId))) {
      throw new AssertionError("a new movement reused an old entry id");
    }
    balances.computeIfPresent(from, (id, balance) -> balance - amount.minorUnits());
    balances.computeIfPresent(to, (id, balance) -> balance + amount.minorUnits());
    entries.add(new Entry(entryId, isReversal, from, to, amount));
    return new Completed(entryId, transferId, from, to, amount);
  }
}
