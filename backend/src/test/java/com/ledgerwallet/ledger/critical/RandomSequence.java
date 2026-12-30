package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.critical.LedgerModel.Amounts;
import com.ledgerwallet.ledger.critical.LedgerModel.Hold;
import com.ledgerwallet.ledger.critical.LedgerModel.HoldState;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.HoldService;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.RefundService;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * One random sequence, compared with its own {@link LedgerModel} after every step. Every choice
 * comes from the seed, so the same seed repeats it.
 *
 * <p>About one sequence in five also makes holds overdue and runs the expiry job. The job works on
 * the whole database, so two such sequences at once would expire each other's holds: they must run
 * one after another. The others have no overdue holds, so the job cannot touch them and they can
 * run at any time. See {@link #makesHoldsOverdue}.
 */
final class RandomSequence {

  /** What every sequence uses. {@code makeOverdue} moves a hold's deadline into the past. */
  record Ledger(
      AccountService accounts,
      TransferService transfers,
      TransferService transfersWithFee,
      long fee,
      ReversalService reversals,
      HoldService holds,
      RefundService refunds,
      Consumer<UUID> makeOverdue,
      JdbcClient jdbc,
      UUID funding,
      UUID feeIncome) {}

  private record HoldRow(String status, long captured) {}

  private record TransferRow(long refunded, long fee) {}

  private final Ledger ledger;
  private final long seed;
  private final SplittableRandom random;
  private final boolean makesHoldsOverdue;
  private final boolean makesManyHolds;
  private final TransferService transfers;
  private final long fee;
  private final LedgerModel model;
  private final SequenceNames names;
  private final Tally tally;
  private final List<UUID> accounts = new ArrayList<>();
  // The first command sent with each caller and key, for replaying and for changing.
  private final List<Object> originals = new ArrayList<>();
  private final List<String> history = new ArrayList<>();

  RandomSequence(long seed, Ledger ledger, Tally tally) {
    this.seed = seed;
    this.ledger = ledger;
    this.tally = tally;
    this.random = new SplittableRandom(seed);
    this.makesHoldsOverdue = random.nextInt(5) == 0;
    this.makesManyHolds = random.nextInt(8) == 0;
    boolean charged = random.nextBoolean();
    this.transfers = charged ? ledger.transfersWithFee() : ledger.transfers();
    this.fee = charged ? ledger.fee() : 0;
    this.model = new LedgerModel(ledger.funding(), ledger.feeIncome(), fee);
    this.names = new SequenceNames(model);
  }

  long seed() {
    return seed;
  }

  /** If true, never run this at the same time as another sequence that also says true. */
  boolean makesHoldsOverdue() {
    return makesHoldsOverdue;
  }

  LedgerModel model() {
    return model;
  }

  List<String> history() {
    return history;
  }

  void run() {
    UUID alice = UUID.randomUUID();
    UUID bob = UUID.randomUUID();
    UUID operator = UUID.randomUUID();
    names.put(alice, "alice");
    names.put(bob, "bob");
    names.put(operator, "operator");
    names.put(ledger.funding(), "TEST_FUNDING");
    Map<UUID, UUID> owners = new HashMap<>();
    open(alice, "USD", "alice-1", owners);
    open(alice, "USD", "alice-2", owners);
    open(bob, "USD", "bob-1", owners);
    open(alice, "EUR", "alice-eur", owners);
    RandomCommands commands =
        new RandomCommands(random, model, operator, ledger.funding(), fee, accounts, owners);

    int length = 5 + random.nextInt(26);
    for (int step = 0; step < length; step++) {
      if (makesManyHolds && step == 2) { // once there is money
        // Chance alone would almost never reach the limit on active holds.
        for (int i = 0; i < 12; i++) {
          sendAndCompare("hold", commands.smallHold());
          assertAmounts();
        }
      }
      boolean waiting = model.holds().stream().anyMatch(Hold::isUnfinished);
      if (makesHoldsOverdue && waiting && commands.chance(35)) {
        letTimePass(commands);
      } else {
        sendSomething(commands);
      }
      assertAmounts();
    }
    if (makesHoldsOverdue) {
      // Leave no overdue hold behind, or the next sequence's job would expire it.
      runExpiryJob();
      assertAmounts();
    }
    assertHoldsAndTransfers();
  }

  private void open(UUID owner, String currency, String name, Map<UUID, UUID> owners) {
    UUID account = ledger.accounts().openAccount(owner, currency);
    accounts.add(account);
    owners.put(account, owner);
    names.put(account, name);
    model.open(account, owner, currency);
  }

  /** Makes a hold overdue, or runs the job. They are separate, so requests can come in between. */
  private void letTimePass(RandomCommands commands) {
    List<Hold> active = model.holds().stream().filter(h -> h.state == HoldState.ACTIVE).toList();
    if (active.isEmpty() || commands.chance(30)) {
      runExpiryJob();
      return;
    }
    Hold hold = commands.oneOf(active);
    record("make overdue", names.hold(hold.id));
    ledger.makeOverdue().accept(hold.id);
    model.makeOverdue(hold);
    tally.add("operation make overdue");
  }

  private void runExpiryJob() {
    record("expiry job", "");
    int expired = ledger.holds().expireOverdue();
    recordOutcome(expired + " expired");
    assertThat(expired).as("holds expired").isEqualTo(model.expireOverdue());
    tally.add("operation expiry job");
    tally.add("completed expiry", expired);
  }

  private void sendSomething(RandomCommands commands) {
    int choice = random.nextInt(100);
    String kind;
    Object command;
    if (history.size() < 2) {
      // Without money nearly everything is refused, so begin with a deposit for each person.
      kind = "deposit";
      command = commands.firstDeposit(accounts.get(history.isEmpty() ? 0 : 2));
    } else if (choice < 9) {
      kind = "replay";
      command = commands.oneOf(originals);
    } else if (choice < 19) {
      Object original = commands.oneOf(originals);
      kind = "changed request";
      command = commands.changed(original);
      tally.add("changed a " + original.getClass().getSimpleName());
    } else if (choice < 27) {
      kind = "deposit";
      command = commands.deposit();
    } else if (choice < 38) {
      kind = "reversal";
      command = commands.reversal();
    } else if (choice < 55) {
      // What a request needs is made first: there is no refund without a transfer.
      boolean possible = !model.transfers().isEmpty();
      kind = possible ? "refund" : "transfer";
      command = possible ? commands.refund() : commands.transfer();
    } else if (choice < 78) {
      boolean possible = !model.holds().isEmpty();
      boolean capture = choice < 69;
      kind = !possible ? "hold" : capture ? "capture" : "release";
      command =
          !possible ? commands.createHold() : capture ? commands.capture() : commands.release();
    } else if (choice < 86) {
      kind = "hold";
      command = commands.createHold();
    } else {
      kind = "transfer";
      command = commands.transfer();
    }
    sendAndCompare(kind, command);
  }

  private void sendAndCompare(String kind, Object command) {
    record(kind, names.describe(command));
    MoneyResult actual = send(command);
    int keysBefore = model.storedKeys();
    MoneyResult expected = model.expect(command, actual);
    recordOutcome(names.describe(actual));
    assertThat(actual).as("result of step %d", history.size()).isEqualTo(expected);
    if (model.storedKeys() > keysBefore) {
      originals.add(command);
    }

    tally.add("operation " + kind);
    if (actual instanceof Completed done && done.fee() != null && !kind.equals("replay")) {
      tally.add("charged a fee");
    }
    if (actual instanceof Rejected rejected) {
      tally.add("refused " + rejected.code());
      if (kind.equals("replay")) {
        tally.add("replayed a refusal");
      }
    } else {
      tally.add(kind.equals("replay") ? "replayed a completion" : "completed " + kind);
    }
  }

  private MoneyResult send(Object command) {
    return switch (command) {
      case DepositCommand c -> transfers.deposit(c);
      case TransferCommand c -> transfers.transfer(c);
      case ReversalCommand c -> ledger.reversals().reverse(c);
      case CreateHoldCommand c -> ledger.holds().create(c);
      case CaptureHoldCommand c -> ledger.holds().capture(c);
      case ReleaseHoldCommand c -> ledger.holds().release(c);
      case RefundCommand c -> ledger.refunds().refund(c);
      default -> throw new IllegalArgumentException("not a command: " + command);
    };
  }

  // Written before the call, so the history shows the step that threw.
  private void record(String kind, String what) {
    history.add("%2d %-15s %s".formatted(history.size() + 1, kind, what));
  }

  private void recordOutcome(String outcome) {
    history.set(history.size() - 1, history.getLast() + " => " + outcome);
  }

  private void assertAmounts() {
    Map<UUID, Amounts> actual = new HashMap<>();
    ledger
        .jdbc()
        .sql(
            """
            SELECT account_id, balance_minor, held_minor
              FROM account_balances
             WHERE account_id IN (:ids)
            """)
        .param("ids", accounts)
        .query(row -> {
          actual.put(row.getObject(1, UUID.class), new Amounts(row.getLong(2), row.getLong(3)));
        });
    assertThat(actual)
        .as("balances and held amounts after step %d", history.size())
        .isEqualTo(model.amounts());
  }

  private void assertHoldsAndTransfers() {
    Map<UUID, HoldRow> holds = new HashMap<>();
    ledger
        .jdbc()
        .sql("SELECT id, status, captured_minor FROM holds WHERE payer_account_id IN (:ids)")
        .param("ids", accounts)
        .query(row -> {
          holds.put(row.getObject(1, UUID.class), new HoldRow(row.getString(2), row.getLong(3)));
        });
    Map<UUID, HoldRow> expectedHolds = new HashMap<>();
    // None is OVERDUE by now, so the model's states and the stored ones have the same names.
    model.holds().forEach(h -> expectedHolds.put(h.id, new HoldRow(h.state.name(), h.captured)));
    assertThat(holds).as("holds at the end").isEqualTo(expectedHolds);

    Map<UUID, TransferRow> transferRows = new HashMap<>();
    ledger
        .jdbc()
        .sql(
            """
            SELECT t.id,
                   (SELECT coalesce(sum(r.amount_minor), 0) FROM refunds r
                     WHERE r.transfer_id = t.id),
                   (SELECT coalesce(sum(p.amount_minor), 0)
                      FROM transfer_fees f JOIN postings p ON p.entry_id = f.entry_id
                     WHERE f.transfer_id = t.id AND p.direction = 'DEBIT')
              FROM transfers t
             WHERE t.from_account_id IN (:ids)
            """)
        .param("ids", accounts)
        .query(row -> {
          transferRows.put(
              row.getObject(1, UUID.class), new TransferRow(row.getLong(2), row.getLong(3)));
        });
    Map<UUID, TransferRow> expectedTransfers = new HashMap<>();
    model.transfers().forEach(t -> expectedTransfers.put(t.id, new TransferRow(t.refunded, t.fee)));
    assertThat(transferRows).as("refunds and fees at the end").isEqualTo(expectedTransfers);
  }
}
