package com.ledgerwallet.ledger.critical;

import com.ledgerwallet.ledger.critical.LedgerModel.Hold;
import com.ledgerwallet.ledger.critical.LedgerModel.Transfer;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.TransferCommand;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;

/**
 * Chooses the next request. Mostly sensible, so that money really moves, with each way of being
 * wrong mixed in. It looks at the model only to aim, for example at an amount one cent too large.
 *
 * <p>Every choice comes from the seeded random numbers and from lists in a fixed order, never from
 * an id's value, so the same seed makes the same choices although ids differ on every run.
 */
final class RandomCommands {

  private final SplittableRandom random;
  private final LedgerModel model;
  private final UUID alice;
  private final UUID bob;
  private final UUID operator;
  private final UUID funding;
  private final long fee;
  // Three US dollar accounts, then one in euros.
  private final List<UUID> accounts;
  private final Map<UUID, UUID> owners;
  private final List<String> keys = new ArrayList<>();

  RandomCommands(
      SplittableRandom random,
      LedgerModel model,
      UUID operator,
      UUID funding,
      long fee,
      List<UUID> accounts,
      Map<UUID, UUID> owners) {
    this.random = random;
    this.model = model;
    this.operator = operator;
    this.funding = funding;
    this.fee = fee;
    this.accounts = accounts;
    this.owners = owners;
    this.alice = owners.get(accounts.get(0));
    this.bob = owners.get(accounts.get(2));
  }

  boolean chance(int percent) {
    return random.nextInt(100) < percent;
  }

  <T> T oneOf(List<T> choices) {
    return choices.get(random.nextInt(choices.size()));
  }

  /** Always accepted. */
  DepositCommand firstDeposit(UUID account) {
    Money amount = new Money(100 + random.nextInt(400), "USD");
    return new DepositCommand(owners.get(account), key(), account, amount);
  }

  DepositCommand deposit() {
    UUID account = anyAccount();
    long amount = chance(8) ? 0 : chance(8) ? -1 - random.nextInt(50) : 1 + random.nextInt(300);
    return new DepositCommand(callerFor(account), key(), account, inCurrencyOf(account, amount));
  }

  TransferCommand transfer() {
    UUID from = payer();
    UUID to = payee(from);
    // With a fee, the most that can be sent is less than what is available.
    long amount = amountUpTo(model.available(from) - fee);
    return new TransferCommand(callerFor(from), key(), from, to, inCurrencyOf(from, amount));
  }

  ReversalCommand reversal() {
    UUID caller = chance(85) ? operator : chance(50) ? alice : bob;
    // Aims at transfers now and then, because only they can be refused as already refunded.
    boolean aimed = !model.transfers().isEmpty() && chance(35);
    return new ReversalCommand(
        caller, key(), aimed ? idOr(oneOf(model.transfers()).entry.id()) : anyEntry());
  }

  CreateHoldCommand createHold() {
    UUID payer = payer();
    UUID payee = payee(payer);
    long amount = amountUpTo(model.available(payer));
    return new CreateHoldCommand(
        callerFor(payer), key(), payer, payee, inCurrencyOf(payer, amount));
  }

  /** One cent, always from the same account to the same person. */
  CreateHoldCommand smallHold() {
    return new CreateHoldCommand(
        alice, key(), accounts.get(0), accounts.get(2), new Money(1, "USD"));
  }

  CaptureHoldCommand capture() {
    Hold hold = aimedHold();
    Money amount = inCurrencyOf(hold.payee, amountUpTo(hold.amount.minorUnits()));
    return new CaptureHoldCommand(callerFor(hold.payee), key(), idOr(hold.id), amount);
  }

  ReleaseHoldCommand release() {
    Hold hold = aimedHold();
    return new ReleaseHoldCommand(callerFor(hold.payee), key(), idOr(hold.id));
  }

  RefundCommand refund() {
    List<Transfer> refundable = model.transfers().stream().filter(t -> t.refundable() > 0).toList();
    Transfer transfer =
        !refundable.isEmpty() && chance(70) ? oneOf(refundable) : oneOf(model.transfers());
    UUID recipient = transfer.entry.to();
    Money amount = inCurrencyOf(recipient, amountUpTo(transfer.refundable()));
    return new RefundCommand(callerFor(recipient), key(), idOr(transfer.id), amount);
  }

  /** The same caller and key, with one thing about the request different. */
  Object changed(Object original) {
    return switch (original) {
      case DepositCommand c -> {
        UUID caller = c.callerId();
        String key = c.idempotencyKey();
        Money amount = c.amount();
        yield switch (random.nextInt(4)) {
          case 0 -> new DepositCommand(caller, key, c.accountId(), plusOne(amount));
          case 1 -> new DepositCommand(caller, key, otherThan(c.accountId()), amount);
          case 2 -> new DepositCommand(caller, key, c.accountId(), otherCurrency(amount));
          default -> new ReversalCommand(caller, key, anyEntry());
        };
      }
      case TransferCommand c -> {
        UUID caller = c.callerId();
        String key = c.idempotencyKey();
        UUID from = c.fromAccountId();
        UUID to = c.toAccountId();
        Money amount = c.amount();
        yield switch (random.nextInt(6)) {
          case 0 -> new TransferCommand(caller, key, from, to, plusOne(amount));
          case 1 -> new TransferCommand(caller, key, otherThan(from), to, amount);
          case 2 -> new TransferCommand(caller, key, from, otherThan(to), amount);
          case 3 -> new TransferCommand(caller, key, from, to, otherCurrency(amount));
          // Exactly the same values, so only the kind of operation tells them apart.
          case 4 -> new CreateHoldCommand(caller, key, from, to, amount);
          default -> new DepositCommand(caller, key, from, amount);
        };
      }
      case ReversalCommand c ->
          new ReversalCommand(c.callerId(), c.idempotencyKey(), otherEntry(c.entryId()));
      case CreateHoldCommand c -> {
        UUID caller = c.callerId();
        String key = c.idempotencyKey();
        UUID payer = c.payerAccountId();
        UUID payee = c.payeeAccountId();
        Money amount = c.amount();
        yield switch (random.nextInt(5)) {
          case 0 -> new CreateHoldCommand(caller, key, payer, payee, plusOne(amount));
          case 1 -> new CreateHoldCommand(caller, key, otherThan(payer), payee, amount);
          case 2 -> new CreateHoldCommand(caller, key, payer, otherThan(payee), amount);
          case 3 -> new CreateHoldCommand(caller, key, payer, payee, otherCurrency(amount));
          default -> new TransferCommand(caller, key, payer, payee, amount);
        };
      }
      case CaptureHoldCommand c -> {
        UUID caller = c.callerId();
        String key = c.idempotencyKey();
        Money amount = c.amount();
        yield switch (random.nextInt(5)) {
          case 0 -> new CaptureHoldCommand(caller, key, c.holdId(), plusOne(amount));
          case 1 -> new CaptureHoldCommand(caller, key, otherHold(c.holdId()), amount);
          case 2 -> new CaptureHoldCommand(caller, key, c.holdId(), otherCurrency(amount));
          case 3 -> new RefundCommand(caller, key, c.holdId(), amount);
          default -> new ReleaseHoldCommand(caller, key, c.holdId());
        };
      }
      case ReleaseHoldCommand c ->
          switch (random.nextInt(3)) {
            case 0 ->
                new ReleaseHoldCommand(c.callerId(), c.idempotencyKey(), otherHold(c.holdId()));
            case 1 ->
                new CaptureHoldCommand(
                    c.callerId(), c.idempotencyKey(), c.holdId(), new Money(1, "USD"));
            default -> new ReversalCommand(c.callerId(), c.idempotencyKey(), c.holdId());
          };
      case RefundCommand c -> {
        UUID caller = c.callerId();
        String key = c.idempotencyKey();
        Money amount = c.amount();
        yield switch (random.nextInt(4)) {
          case 0 -> new RefundCommand(caller, key, c.transferId(), plusOne(amount));
          case 1 -> new RefundCommand(caller, key, otherTransfer(c.transferId()), amount);
          case 2 -> new RefundCommand(caller, key, c.transferId(), otherCurrency(amount));
          default -> new CaptureHoldCommand(caller, key, c.transferId(), amount);
        };
      }
      default -> throw new IllegalArgumentException("not a command: " + original);
    };
  }

  /** Zero, negative, exactly the most, one cent too many, or anything that fits. */
  private long amountUpTo(long most) {
    return switch (random.nextInt(20)) {
      case 0 -> 0;
      case 1 -> -1 - random.nextInt(50);
      case 2, 3, 4 -> most;
      case 5, 6 -> most + 1;
      default -> 1 + random.nextLong(Math.max(most, 1));
    };
  }

  /** Usually a new key. Sometimes an old one, which another caller is free to use. */
  private String key() {
    if (!keys.isEmpty() && chance(8)) {
      return oneOf(keys);
    }
    keys.add("key-" + keys.size());
    return keys.getLast();
  }

  private UUID payer() {
    List<UUID> funded = accounts.stream().filter(a -> model.available(a) > 0).toList();
    return chance(85) && !funded.isEmpty() ? oneOf(funded) : anyAccount();
  }

  private UUID payee(UUID payer) {
    return chance(5) ? payer : chance(85) ? otherUsdAccount(payer) : anyAccount();
  }

  private UUID otherUsdAccount(UUID account) {
    int index = random.nextInt(3);
    UUID other = accounts.get(index);
    return other.equals(account) ? accounts.get((index + 1) % 3) : other;
  }

  private UUID anyAccount() {
    if (chance(5)) {
      return unknownId();
    }
    return chance(4) ? funding : oneOf(accounts);
  }

  private UUID callerFor(UUID account) {
    UUID owner = owners.getOrDefault(account, alice);
    return chance(90) ? owner : owner.equals(bob) ? alice : bob;
  }

  private Money inCurrencyOf(UUID account, long amount) {
    Money usual = new Money(amount, account.equals(accounts.get(3)) ? "EUR" : "USD");
    return chance(92) ? usual : otherCurrency(usual);
  }

  // Mostly one that can still be finished, or nearly every request would come too late.
  private Hold aimedHold() {
    List<Hold> unfinished = model.holds().stream().filter(Hold::isUnfinished).toList();
    return !unfinished.isEmpty() && chance(75) ? oneOf(unfinished) : oneOf(model.holds());
  }

  private UUID anyEntry() {
    return model.entries().isEmpty() ? unknownId() : idOr(oneOf(model.entries()).id());
  }

  private UUID otherEntry(UUID entry) {
    UUID other = anyEntry();
    return other.equals(entry) ? unknownId() : other;
  }

  private UUID otherHold(UUID hold) {
    UUID other = oneOf(model.holds()).id;
    return other.equals(hold) ? unknownId() : other;
  }

  private UUID otherTransfer(UUID transfer) {
    UUID other = oneOf(model.transfers()).id;
    return other.equals(transfer) ? unknownId() : other;
  }

  private UUID otherThan(UUID account) {
    int index = random.nextInt(accounts.size());
    UUID other = accounts.get(index);
    return other.equals(account) ? accounts.get((index + 1) % accounts.size()) : other;
  }

  /** Now and then an id that does not exist. */
  private UUID idOr(UUID id) {
    return chance(8) ? unknownId() : id;
  }

  private UUID unknownId() {
    return new UUID(random.nextLong(), random.nextLong());
  }

  private static Money plusOne(Money amount) {
    return new Money(amount.minorUnits() + 1, amount.currency());
  }

  private static Money otherCurrency(Money amount) {
    return new Money(amount.minorUnits(), amount.currency().equals("USD") ? "EUR" : "USD");
  }
}
