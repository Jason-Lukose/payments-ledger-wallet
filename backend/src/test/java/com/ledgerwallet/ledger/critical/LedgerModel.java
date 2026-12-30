package com.ledgerwallet.ledger.critical;

import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Fee;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.TransferCommand;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the ledger should do, written from the rules in PLAN.md and docs/plans/milestone-2.md with
 * plain maps. It shares only the command and result types with production, never any logic.
 *
 * <p>The plans do not say which code wins when a request breaks two rules at once. The order of the
 * checks below is the order the services document by behaviour, and is pinned here.
 */
final class LedgerModel {

  /** A customer account. Anything not listed here is unknown or a system account. */
  private record Account(UUID owner, String currency) {}

  /** What an account has, and how much of that is reserved by its holds. */
  record Amounts(long posted, long held) {

    long available() {
      return posted - held;
    }
  }

  /** A posted entry. {@code from} was debited and {@code to} credited. */
  record Entry(UUID id, boolean canBeReversed, UUID from, UUID to, Money amount) {}

  /** OVERDUE is past its deadline but still reserving money, because the job has not run yet. */
  enum HoldState {
    ACTIVE,
    OVERDUE,
    CAPTURED,
    RELEASED,
    EXPIRED
  }

  static final class Hold {
    final UUID id;
    final UUID payer;
    final UUID payee;
    final Money amount;
    final Instant expiresAt;
    HoldState state = HoldState.ACTIVE;
    long captured;

    private Hold(UUID id, UUID payer, UUID payee, Money amount, Instant expiresAt) {
      this.id = id;
      this.payer = payer;
      this.payee = payee;
      this.amount = amount;
      this.expiresAt = expiresAt;
    }

    boolean isUnfinished() {
      return state == HoldState.ACTIVE || state == HoldState.OVERDUE;
    }
  }

  static final class Transfer {
    final UUID id;
    final Entry entry;
    final long fee;
    long refunded;

    private Transfer(UUID id, Entry entry, long fee) {
      this.id = id;
      this.entry = entry;
      this.fee = fee;
    }

    long refundable() {
      return entry.amount().minorUnits() - refunded;
    }
  }

  private record KeyOfCaller(UUID caller, String key) {}

  private record Stored(Object command, MoneyResult result) {}

  private final UUID funding;
  private final UUID feeIncome;
  private final long fee;
  private final Map<UUID, Account> accounts = new HashMap<>();
  private final Map<UUID, Amounts> amounts = new HashMap<>();
  private final Map<UUID, Long> systemBalances = new HashMap<>();
  private final Map<KeyOfCaller, Stored> keys = new HashMap<>();
  private final List<Entry> entries = new ArrayList<>();
  private final Set<UUID> reversed = new HashSet<>();
  private final List<Transfer> transfers = new ArrayList<>();
  private final List<Hold> holds = new ArrayList<>();

  /** {@code fee} is charged for every transfer; 0 means there are no fees. */
  LedgerModel(UUID funding, UUID feeIncome, long fee) {
    this.funding = funding;
    this.feeIncome = feeIncome;
    this.fee = fee;
  }

  void open(UUID account, UUID owner, String currency) {
    accounts.put(account, new Account(owner, currency));
    amounts.put(account, new Amounts(0, 0));
  }

  /** Customer accounts only. The system accounts are shared, so they are checked after the run. */
  Map<UUID, Amounts> amounts() {
    return amounts;
  }

  /** What this sequence alone added to TEST_FUNDING or FEE_INCOME. */
  long systemBalance(UUID account) {
    return systemBalances.getOrDefault(account, 0L);
  }

  /** What can be spent. Held money cannot. */
  long available(UUID account) {
    return amounts.containsKey(account) ? amounts.get(account).available() : 0;
  }

  List<Entry> entries() {
    return entries;
  }

  List<Transfer> transfers() {
    return transfers;
  }

  List<Hold> holds() {
    return holds;
  }

  int storedKeys() {
    return keys.size();
  }

  /**
   * The result this command must have, applied to the model. The database chooses the ids and a
   * hold's deadline, so for something new those are copied from {@code actual}.
   */
  MoneyResult expect(Object command, MoneyResult actual) {
    KeyOfCaller key =
        switch (command) {
          case DepositCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case TransferCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case ReversalCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case CreateHoldCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case CaptureHoldCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case ReleaseHoldCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
          case RefundCommand c -> new KeyOfCaller(c.callerId(), c.idempotencyKey());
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
          case CreateHoldCommand c -> createHold(c, actual);
          case CaptureHoldCommand c -> capture(c, actual);
          case ReleaseHoldCommand c -> release(c);
          case RefundCommand c -> refund(c, actual);
          default -> throw new IllegalArgumentException("not a command: " + command);
        };
    keys.put(key, new Stored(command, result));
    return result;
  }

  /** The hold's deadline passed. Nothing else changes until the job runs. */
  void makeOverdue(Hold hold) {
    hold.state = HoldState.OVERDUE;
  }

  /** The expiry job gives back what overdue holds reserved. Returns how many there were. */
  int expireOverdue() {
    List<Hold> overdue = holds.stream().filter(h -> h.state == HoldState.OVERDUE).toList();
    overdue.forEach(hold -> finish(hold, HoldState.EXPIRED));
    return overdue.size();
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
    return completed(post(true, funding, c.accountId(), c.amount(), entryIdOf(actual)), null);
  }

  private MoneyResult transfer(TransferCommand c, MoneyResult actual) {
    Code refusal = paymentRefusal(c.callerId(), c.fromAccountId(), c.toAccountId(), c.amount());
    if (refusal != null) {
      return new Rejected(refusal);
    }
    // A fee needs an account to go to, and only US dollars have one.
    if (fee > 0 && !c.amount().currency().equals("USD")) {
      return new Rejected(Code.UNSUPPORTED_CURRENCY);
    }
    // Rule 5 and B1: the sender can spend only what is not held, and pays the fee on top.
    if (c.amount().minorUnits() + fee > available(c.fromAccountId())) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }
    Completed done = actual instanceof Completed completed ? completed : null;
    UUID transferId = done == null ? null : done.transferId();
    if (done != null && transferId == null) {
      throw new AssertionError("a transfer completed without a transfer id");
    }
    Entry entry = post(true, c.fromAccountId(), c.toAccountId(), c.amount(), entryIdOf(actual));
    transfers.add(new Transfer(transferId, entry, fee));
    Fee charged = null;
    if (fee > 0) {
      Money amount = new Money(fee, "USD");
      UUID feeEntryId = done == null || done.fee() == null ? null : done.fee().entryId();
      post(true, c.fromAccountId(), feeIncome, amount, feeEntryId);
      charged = new Fee(feeEntryId, amount);
    }
    return new Completed(entry.id(), transferId, entry.from(), entry.to(), entry.amount(), charged);
  }

  // A7: full amount, once per entry. A reversal or a refund cannot be reversed.
  private MoneyResult reversal(ReversalCommand c, MoneyResult actual) {
    Entry original =
        entries.stream().filter(e -> e.id().equals(c.entryId())).findFirst().orElse(null);
    if (original == null) {
      return new Rejected(Code.ENTRY_NOT_FOUND);
    }
    // Nobody decides about their own money, operator or not.
    if (isOwner(c.callerId(), original.from()) || isOwner(c.callerId(), original.to())) {
      return new Rejected(Code.OWN_ENTRY_REVERSAL);
    }
    if (!original.canBeReversed()) {
      return new Rejected(Code.ENTRY_NOT_REVERSIBLE);
    }
    if (reversed.contains(original.id())) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    // B3: even a partly refunded transfer cannot be reversed.
    if (transfers.stream().anyMatch(t -> t.entry.equals(original) && t.refunded > 0)) {
      return new Rejected(Code.ALREADY_REFUNDED);
    }
    // The money goes back from whoever received it. Funding may go negative, customers may not.
    UUID payer = original.to();
    if (accounts.containsKey(payer) && original.amount().minorUnits() > available(payer)) {
      return new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS);
    }
    reversed.add(original.id());
    return completed(
        post(false, payer, original.from(), original.amount(), entryIdOf(actual)), null);
  }

  private MoneyResult createHold(CreateHoldCommand c, MoneyResult actual) {
    Code refusal = paymentRefusal(c.callerId(), c.payerAccountId(), c.payeeAccountId(), c.amount());
    if (refusal != null) {
      return new Rejected(refusal);
    }
    // At most ten at a time from one payer to one payee. Overdue ones no longer count.
    long active =
        holds.stream()
            .filter(h -> h.payer.equals(c.payerAccountId()) && h.payee.equals(c.payeeAccountId()))
            .filter(h -> h.state == HoldState.ACTIVE)
            .count();
    if (active >= 10) {
      return new Rejected(Code.TOO_MANY_HOLDS);
    }
    if (c.amount().minorUnits() > available(c.payerAccountId())) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }
    HoldChanged created = actual instanceof HoldChanged changed ? changed : null;
    Hold hold =
        new Hold(
            created == null ? null : created.holdId(),
            c.payerAccountId(),
            c.payeeAccountId(),
            c.amount(),
            created == null ? null : created.expiresAt());
    if (holds.stream().anyMatch(h -> h.id.equals(hold.id))) {
      throw new AssertionError("a new hold reused an old id");
    }
    holds.add(hold);
    changeHeld(hold.payer, hold.amount.minorUnits());
    return holdChanged(hold, HoldStatus.ACTIVE);
  }

  private MoneyResult capture(CaptureHoldCommand c, MoneyResult actual) {
    Hold hold = holdForPayee(c.holdId(), c.callerId());
    if (hold == null) {
      return new Rejected(Code.HOLD_NOT_FOUND);
    }
    if (c.amount().minorUnits() <= 0) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (!c.amount().currency().equals(hold.amount.currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    if (c.amount().minorUnits() > hold.amount.minorUnits()) {
      return new Rejected(Code.CAPTURE_EXCEEDS_HOLD);
    }
    if (hold.state != HoldState.ACTIVE) {
      return new Rejected(whyFinished(hold));
    }
    // B2: a capture happens once, and whatever it does not take is released.
    finish(hold, HoldState.CAPTURED);
    hold.captured = c.amount().minorUnits();
    return completed(post(true, hold.payer, hold.payee, c.amount(), entryIdOf(actual)), null);
  }

  private MoneyResult release(ReleaseHoldCommand c) {
    Hold hold = holdForPayee(c.holdId(), c.callerId());
    if (hold == null) {
      return new Rejected(Code.HOLD_NOT_FOUND);
    }
    if (hold.state != HoldState.ACTIVE) {
      return new Rejected(whyFinished(hold));
    }
    finish(hold, HoldState.RELEASED);
    return holdChanged(hold, HoldStatus.RELEASED);
  }

  // The recipient may send back up to what was sent, in parts. A fee is not returned (B8).
  private MoneyResult refund(RefundCommand c, MoneyResult actual) {
    Transfer transfer =
        transfers.stream().filter(t -> t.id.equals(c.transferId())).findFirst().orElse(null);
    // B5: someone else's transfer looks the same as a missing one.
    if (transfer == null || !isOwner(c.callerId(), transfer.entry.to())) {
      return new Rejected(Code.TRANSFER_NOT_FOUND);
    }
    if (c.amount().minorUnits() <= 0) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (!c.amount().currency().equals(transfer.entry.amount().currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    if (reversed.contains(transfer.entry.id())) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    if (c.amount().minorUnits() > transfer.refundable()) {
      return new Rejected(Code.REFUND_EXCEEDS_TRANSFER);
    }
    if (c.amount().minorUnits() > available(transfer.entry.to())) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }
    transfer.refunded += c.amount().minorUnits();
    Entry entry =
        post(false, transfer.entry.to(), transfer.entry.from(), c.amount(), entryIdOf(actual));
    return completed(entry, transfer.id);
  }

  /** Why nobody may pay this way, whatever the funds, or null. A hold is a payment made later. */
  private Code paymentRefusal(UUID caller, UUID fromId, UUID toId, Money amount) {
    if (amount.minorUnits() <= 0) {
      return Code.INVALID_AMOUNT;
    }
    if (fromId.equals(toId)) {
      return Code.SAME_ACCOUNT;
    }
    if (!isOwner(caller, fromId) || !accounts.containsKey(toId)) {
      return Code.ACCOUNT_NOT_FOUND;
    }
    // A2: no currency exchange.
    if (!accounts.get(fromId).currency().equals(amount.currency())
        || !accounts.get(toId).currency().equals(amount.currency())) {
      return Code.CURRENCY_MISMATCH;
    }
    return null;
  }

  private boolean isOwner(UUID caller, UUID account) {
    return accounts.containsKey(account) && accounts.get(account).owner().equals(caller);
  }

  // Only the payee may finish a hold, and to anyone else it looks missing (B5).
  private Hold holdForPayee(UUID holdId, UUID caller) {
    return holds.stream()
        .filter(h -> h.id.equals(holdId) && isOwner(caller, h.payee))
        .findFirst()
        .orElse(null);
  }

  // The caller hears the same whether or not the job has got to an overdue hold yet.
  private static Code whyFinished(Hold hold) {
    return hold.state == HoldState.OVERDUE || hold.state == HoldState.EXPIRED
        ? Code.HOLD_EXPIRED
        : Code.HOLD_NOT_ACTIVE;
  }

  private void finish(Hold hold, HoldState outcome) {
    hold.state = outcome;
    changeHeld(hold.payer, -hold.amount.minorUnits());
  }

  private void changeHeld(UUID account, long change) {
    amounts.compute(account, (id, old) -> new Amounts(old.posted(), old.held() + change));
  }

  // If the ledger refused what should have moved, the null id makes the comparison fail.
  private static UUID entryIdOf(MoneyResult actual) {
    return actual instanceof Completed done ? done.entryId() : null;
  }

  private static Completed completed(Entry entry, UUID transferId) {
    return new Completed(entry.id(), transferId, entry.from(), entry.to(), entry.amount());
  }

  private static HoldChanged holdChanged(Hold hold, HoldStatus status) {
    return new HoldChanged(hold.id, status, hold.payer, hold.payee, hold.amount, hold.expiresAt);
  }

  private Entry post(boolean canBeReversed, UUID from, UUID to, Money amount, UUID entryId) {
    if (entryId != null && entries.stream().anyMatch(e -> e.id().equals(entryId))) {
      throw new AssertionError("a new movement reused an old entry id");
    }
    addToBalance(from, -amount.minorUnits());
    addToBalance(to, amount.minorUnits());
    Entry entry = new Entry(entryId, canBeReversed, from, to, amount);
    entries.add(entry);
    return entry;
  }

  private void addToBalance(UUID account, long change) {
    if (accounts.containsKey(account)) {
      amounts.compute(account, (id, old) -> new Amounts(old.posted() + change, old.held()));
    } else {
      systemBalances.merge(account, change, Long::sum);
    }
  }
}
