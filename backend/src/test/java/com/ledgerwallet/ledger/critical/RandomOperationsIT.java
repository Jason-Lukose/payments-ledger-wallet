package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PLAN.md task 18: thousands of short random sequences of money operations, each result and every
 * balance compared with {@link LedgerModel} after every step.
 *
 * <p>Each sequence has its own accounts, callers and seed, so it can be run again on its own:
 * {@code LEDGER_SEQUENCE_SEED=<seed> make test T=RandomOperationsIT}
 */
class RandomOperationsIT extends OwnDatabaseTestBase {

  private static final long REGRESSION_SEED = 20261229L;
  private static final int REGRESSION_SEQUENCES = 200;
  private static final int RANDOM_SEQUENCES = 2_000;
  private static final int THREADS = 6;
  private static final int RECONCILE_EVERY = 500;

  @Autowired AccountService accountService;
  @Autowired TransferService transferService;
  @Autowired ReversalService reversalService;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  /** How often each operation and outcome happened, to prove the run was not vacuous. */
  private final Map<String, LongAdder> seen = new ConcurrentHashMap<>();

  private final AtomicInteger finished = new AtomicInteger();
  private final AtomicReference<Throwable> failure = new AtomicReference<>();

  @Test
  void theLedgerAgreesWithTheModel() throws Exception {
    String replaySeed = System.getenv("LEDGER_SEQUENCE_SEED");
    List<Long> seeds = new ArrayList<>();
    if (replaySeed != null) {
      System.out.println("Running only the sequence with seed " + replaySeed);
      seeds.add(Long.parseLong(replaySeed));
    } else {
      long baseSeed = new SplittableRandom().nextLong();
      System.out.println("Regression seed " + REGRESSION_SEED + ", random base seed " + baseSeed);
      addSeeds(seeds, REGRESSION_SEED, REGRESSION_SEQUENCES);
      addSeeds(seeds, baseSeed, RANDOM_SEQUENCES);
    }
    UUID funding =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = 'USD'")
            .query(UUID.class)
            .single();

    long start = System.nanoTime();
    List<LedgerModel> models = new ArrayList<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
      List<Future<LedgerModel>> running =
          seeds.stream().map(seed -> threads.submit(() -> run(seed, funding))).toList();
      for (Future<LedgerModel> sequence : running) {
        LedgerModel model = sequence.get();
        if (model != null) {
          models.add(model);
        }
      }
    }
    if (failure.get() != null) {
      throw new AssertionError(failure.get().getMessage(), failure.get().getCause());
    }
    Duration took = Duration.ofNanos(System.nanoTime() - start);

    assertLedgerMatches(models, funding);
    long operations =
        seen.entrySet().stream()
            .filter(e -> e.getKey().startsWith("operation "))
            .mapToLong(e -> e.getValue().sum())
            .sum();
    System.out.println(
        "%d sequences, %d operations, %d ms on %d threads"
            .formatted(models.size(), operations, took.toMillis(), THREADS));
    new TreeMap<>(seen).forEach((what, count) -> System.out.println("  " + what + ": " + count));
    if (replaySeed == null) {
      assertEverythingHappened();
    }
  }

  private static void addSeeds(List<Long> seeds, long baseSeed, int count) {
    SplittableRandom random = new SplittableRandom(baseSeed);
    for (int i = 0; i < count; i++) {
      seeds.add(random.nextLong());
    }
  }

  /** Returns the model at the end, or null if this or an earlier sequence failed. */
  private LedgerModel run(long seed, UUID funding) {
    if (failure.get() != null) {
      return null;
    }
    Sequence sequence = new Sequence(seed, funding);
    try {
      sequence.run();
      if (finished.incrementAndGet() % RECONCILE_EVERY == 0) {
        // Other sequences are still writing; reconciliation reads one consistent snapshot.
        ReconciliationReport report = reconciliation.reconcile();
        assertThat(report.isClean()).as("reconciliation during the run: %s", report).isTrue();
      }
      return sequence.model;
    } catch (Throwable problem) {
      String message =
          "Sequence seed %d failed. Rerun it with:%n  LEDGER_SEQUENCE_SEED=%d make test T=%s%n%s%n%s"
              .formatted(
                  seed,
                  seed,
                  getClass().getSimpleName(),
                  String.join(System.lineSeparator(), sequence.history),
                  problem);
      System.out.println(message);
      failure.compareAndSet(null, new AssertionError(message, problem));
      return null;
    }
  }

  private void assertLedgerMatches(List<LedgerModel> models, UUID funding) {
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as("%s", report).isTrue();
    long entries = models.stream().mapToLong(m -> m.entries().size()).sum();
    assertThat(report.entriesChecked()).isEqualTo(entries);
    assertThat(count("transfers")).isEqualTo(models.stream().mapToLong(m -> m.transfers()).sum());
    assertThat(count("idempotency_keys"))
        .isEqualTo(models.stream().mapToLong(m -> m.storedKeys()).sum());
    // Double entry: what customers hold is exactly what funding is short.
    long held =
        models.stream()
            .flatMap(m -> m.balances().values().stream())
            .mapToLong(Long::longValue)
            .sum();
    assertThat(balancesOf(List.of(funding)).get(funding)).isEqualTo(-held);
  }

  private void assertEverythingHappened() {
    for (String kind : List.of("deposit", "transfer", "reversal", "replay", "changed request")) {
      assertHappened("operation " + kind, 1_000);
    }
    for (String kind : List.of("deposit", "transfer", "reversal")) {
      assertHappened("completed " + kind, 500);
    }
    assertHappened("replayed a completion", 500);
    assertHappened("replayed a refusal", 500);
    for (Code code : Code.values()) {
      assertHappened("refused " + code, 100);
    }
  }

  private void assertHappened(String what, long atLeast) {
    assertThat(seen.containsKey(what) ? seen.get(what).sum() : 0).as(what).isGreaterThan(atLeast);
  }

  private void tally(String what) {
    seen.computeIfAbsent(what, w -> new LongAdder()).increment();
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }

  private Map<UUID, Long> balancesOf(List<UUID> accounts) {
    Map<UUID, Long> balances = new HashMap<>();
    jdbc.sql("SELECT account_id, balance_minor FROM account_balances WHERE account_id IN (:ids)")
        .param("ids", accounts)
        .query(row -> {
          balances.put(row.getObject(1, UUID.class), row.getLong(2));
        });
    return balances;
  }

  /** One random sequence. Every choice comes from the seed, so the same seed repeats it. */
  private final class Sequence {

    private final SplittableRandom random;
    private final UUID funding;
    private final LedgerModel model;
    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final UUID operator = UUID.randomUUID();
    private final List<UUID> accounts = new ArrayList<>();
    private final Map<UUID, String> names = new HashMap<>();
    // The first command sent with each caller and key, for replaying and for changing.
    private final List<Object> originals = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    final List<String> history = new ArrayList<>();

    Sequence(long seed, UUID funding) {
      this.random = new SplittableRandom(seed);
      this.funding = funding;
      this.model = new LedgerModel(funding);
      names.put(alice, "alice");
      names.put(bob, "bob");
      names.put(operator, "operator");
      names.put(funding, "TEST_FUNDING");
    }

    void run() {
      open(alice, "USD", "alice-1");
      open(alice, "USD", "alice-2");
      open(bob, "USD", "bob-1");
      open(alice, "EUR", "alice-eur");
      int length = 5 + random.nextInt(26);
      for (int step = 1; step <= length; step++) {
        step(step);
      }
    }

    private void open(UUID owner, String currency, String name) {
      UUID account = accountService.openAccount(owner, currency);
      accounts.add(account);
      names.put(account, name);
      model.open(account, owner, currency);
    }

    private void step(int step) {
      int choice = random.nextInt(100);
      String kind;
      Object command;
      if (choice >= 72 && !originals.isEmpty()) {
        Object original = originals.get(random.nextInt(originals.size()));
        kind = choice < 86 ? "replay" : "changed request";
        command = choice < 86 ? original : changed(original);
      } else if (choice < 25 || choice >= 72) {
        kind = "deposit";
        command = newDeposit();
      } else if (choice < 52) {
        kind = "transfer";
        command = newTransfer();
      } else {
        kind = "reversal";
        command = newReversal();
      }
      // Written before the call, so the history shows the step that threw.
      history.add("%2d %-15s %s".formatted(step, kind, describe(command)));

      MoneyResult actual = send(command);
      int keysBefore = model.storedKeys();
      MoneyResult expected = model.expect(command, actual);
      history.set(step - 1, history.get(step - 1) + " => " + describe(actual));
      assertThat(actual).as("result of step %d", step).isEqualTo(expected);
      assertThat(balancesOf(accounts))
          .as("balances after step %d", step)
          .isEqualTo(model.balances());

      tally("operation " + kind);
      if (model.storedKeys() > keysBefore) {
        originals.add(command);
      }
      if (actual instanceof Rejected rejected) {
        tally("refused " + rejected.code());
      }
      if (kind.equals("replay")) {
        tally(actual instanceof Completed ? "replayed a completion" : "replayed a refusal");
      } else if (actual instanceof Completed) {
        tally("completed " + kind);
      }
    }

    private MoneyResult send(Object command) {
      return switch (command) {
        case DepositCommand c -> transferService.deposit(c);
        case TransferCommand c -> transferService.transfer(c);
        case ReversalCommand c -> reversalService.reverse(c);
        default -> throw new IllegalArgumentException("not a command: " + command);
      };
    }

    private DepositCommand newDeposit() {
      UUID account = anyAccount();
      UUID caller = callerFor(account);
      long amount = chance(8) ? 0 : chance(8) ? -1 - random.nextInt(50) : 1 + random.nextInt(300);
      return new DepositCommand(caller, key(), account, new Money(amount, currencyFor(account)));
    }

    // Mostly sensible, so that money really moves, with each way of being wrong mixed in.
    private TransferCommand newTransfer() {
      UUID from = chance(75) ? fundedAccount() : anyAccount();
      UUID to = chance(5) ? from : chance(75) ? otherUsdAccount(from) : anyAccount();
      long balance = model.balance(from);
      long amount =
          switch (random.nextInt(20)) {
            case 0 -> 0;
            case 1 -> -1 - random.nextInt(50);
            case 2, 3, 4 -> balance;
            case 5, 6 -> balance + 1;
            default -> 1 + random.nextLong(Math.max(balance, 1));
          };
      return new TransferCommand(
          callerFor(from), key(), from, to, new Money(amount, currencyFor(from)));
    }

    private UUID fundedAccount() {
      List<UUID> funded = accounts.stream().filter(a -> model.balance(a) > 0).toList();
      return funded.isEmpty() ? anyAccount() : funded.get(random.nextInt(funded.size()));
    }

    // The first three accounts are the US dollar ones.
    private UUID otherUsdAccount(UUID account) {
      int index = random.nextInt(3);
      UUID other = accounts.get(index);
      return other.equals(account) ? accounts.get((index + 1) % 3) : other;
    }

    private ReversalCommand newReversal() {
      UUID caller = chance(85) ? operator : chance(50) ? alice : bob;
      return new ReversalCommand(caller, key(), anyEntry());
    }

    /** The same caller and key, with one thing about the request different. */
    private Object changed(Object original) {
      return switch (original) {
        case DepositCommand c -> {
          Money amount = c.amount();
          yield switch (random.nextInt(4)) {
            case 0 ->
                new DepositCommand(
                    c.callerId(), c.idempotencyKey(), c.accountId(), plusOne(amount));
            case 1 ->
                new DepositCommand(
                    c.callerId(), c.idempotencyKey(), otherThan(c.accountId()), amount);
            case 2 ->
                new DepositCommand(
                    c.callerId(), c.idempotencyKey(), c.accountId(), otherCurrency(amount));
            default -> new ReversalCommand(c.callerId(), c.idempotencyKey(), anyEntry());
          };
        }
        case TransferCommand c -> {
          UUID caller = c.callerId();
          String key = c.idempotencyKey();
          UUID from = c.fromAccountId();
          UUID to = c.toAccountId();
          Money amount = c.amount();
          yield switch (random.nextInt(5)) {
            case 0 -> new TransferCommand(caller, key, from, to, plusOne(amount));
            case 1 -> new TransferCommand(caller, key, otherThan(from), to, amount);
            case 2 -> new TransferCommand(caller, key, from, otherThan(to), amount);
            case 3 -> new TransferCommand(caller, key, from, to, otherCurrency(amount));
            default -> new DepositCommand(caller, key, from, amount);
          };
        }
        case ReversalCommand c ->
            new ReversalCommand(c.callerId(), c.idempotencyKey(), otherEntry(c.entryId()));
        default -> throw new IllegalArgumentException("not a command: " + original);
      };
    }

    private boolean chance(int percent) {
      return random.nextInt(100) < percent;
    }

    /** Usually a new key. Sometimes an old one, which another caller is free to use. */
    private String key() {
      if (!keys.isEmpty() && chance(8)) {
        return keys.get(random.nextInt(keys.size()));
      }
      keys.add("key-" + keys.size());
      return keys.getLast();
    }

    private UUID anyAccount() {
      if (chance(5)) {
        return unknownId();
      }
      return chance(4) ? funding : accounts.get(random.nextInt(accounts.size()));
    }

    private UUID callerFor(UUID account) {
      boolean bobs = names.getOrDefault(account, "").startsWith("bob");
      UUID owner = bobs ? bob : alice;
      return chance(90) ? owner : bobs ? alice : bob;
    }

    private String currencyFor(UUID account) {
      String usual = "alice-eur".equals(names.get(account)) ? "EUR" : "USD";
      return chance(92) ? usual : usual.equals("USD") ? "EUR" : "USD";
    }

    private UUID anyEntry() {
      List<LedgerModel.Entry> entries = model.entries();
      if (entries.isEmpty() || chance(10)) {
        return unknownId();
      }
      return entries.get(random.nextInt(entries.size())).id();
    }

    private UUID otherEntry(UUID entry) {
      UUID other = anyEntry();
      return other.equals(entry) ? unknownId() : other;
    }

    private UUID otherThan(UUID account) {
      int index = random.nextInt(accounts.size());
      UUID other = accounts.get(index);
      return other.equals(account) ? accounts.get((index + 1) % accounts.size()) : other;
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

    private String describe(Object value) {
      return switch (value) {
        case DepositCommand c ->
            "%s %s deposit %s into %s"
                .formatted(
                    name(c.callerId()),
                    c.idempotencyKey(),
                    describe(c.amount()),
                    name(c.accountId()));
        case TransferCommand c ->
            "%s %s transfer %s from %s to %s"
                .formatted(
                    name(c.callerId()),
                    c.idempotencyKey(),
                    describe(c.amount()),
                    name(c.fromAccountId()),
                    name(c.toAccountId()));
        case ReversalCommand c ->
            "%s %s reverse %s"
                .formatted(name(c.callerId()), c.idempotencyKey(), entryName(c.entryId()));
        case Money money -> money.minorUnits() + " " + money.currency();
        case Completed done ->
            "completed %s: %s from %s to %s"
                .formatted(
                    entryName(done.entryId()),
                    describe(done.amount()),
                    name(done.fromAccountId()),
                    name(done.toAccountId()));
        case Rejected rejected -> rejected.code().name();
        default -> value.toString();
      };
    }

    private String name(UUID id) {
      return names.getOrDefault(id, "unknown-account");
    }

    // Entries are numbered in the order they were posted in this sequence.
    private String entryName(UUID entryId) {
      for (int i = 0; i < model.entries().size(); i++) {
        if (entryId.equals(model.entries().get(i).id())) {
          return "entry#" + i;
        }
      }
      return "unknown-entry";
    }
  }
}
