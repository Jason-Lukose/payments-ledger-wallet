package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.HoldService;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.RefundService;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.service.TransfersWithFee;
import com.ledgerwallet.ledger.support.OverdueHolds;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PLAN.md task 18: thousands of short random sequences of money operations, each result, balance
 * and held amount compared with {@link LedgerModel} after every step.
 *
 * <p>Each sequence has its own accounts, callers and seed, so it can be run again on its own:
 * {@code LEDGER_SEQUENCE_SEED=<seed> make test T=RandomOperationsIT}
 */
@Import(TransfersWithFee.class)
class RandomOperationsIT extends OwnDatabaseTestBase {

  private static final long REGRESSION_SEED = 20261229L;
  private static final int REGRESSION_SEQUENCES = 200;
  private static final int RANDOM_SEQUENCES = 2_000;
  // One more thread runs the sequences that make holds overdue.
  private static final int THREADS = 5;
  private static final int RECONCILE_EVERY = 500;

  @Autowired AccountService accountService;
  @Autowired TransferService transferService;

  @Autowired
  @Qualifier("transfersWithFee")
  TransferService transfersWithFee;

  @Autowired ReversalService reversalService;
  @Autowired HoldService holdService;
  @Autowired RefundService refundService;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  private final Tally tally = new Tally();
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

    try (Connection owner =
        DriverManager.getConnection(databaseUrl, "ledger_owner", OWNER_PASSWORD)) {
      RandomSequence.Ledger ledger = ledger(owner);
      List<RandomSequence> sequences =
          seeds.stream().map(seed -> new RandomSequence(seed, ledger, tally)).toList();
      long start = System.nanoTime();
      runAll(sequences);
      Duration took = Duration.ofNanos(System.nanoTime() - start);

      assertLedgerMatches(sequences.stream().map(RandomSequence::model).toList(), ledger);
      System.out.println(
          "%d sequences, %d operations, %d ms on %d threads"
              .formatted(
                  sequences.size(), tally.totalOf("operation "), took.toMillis(), THREADS + 1));
    }
    tally.print();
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

  // The owner's connection is used only by sequences that make holds overdue, so by one thread.
  private RandomSequence.Ledger ledger(Connection owner) {
    return new RandomSequence.Ledger(
        accountService,
        transferService,
        transfersWithFee,
        TransfersWithFee.FEE,
        reversalService,
        holdService,
        refundService,
        hold -> {
          try {
            OverdueHolds.backdate(owner, hold);
          } catch (SQLException e) {
            throw new IllegalStateException(e);
          }
        },
        jdbc,
        systemAccount("TEST_FUNDING"),
        systemAccount("FEE_INCOME"));
  }

  /**
   * The expiry job works on every sequence's holds. So the sequences that make holds overdue take
   * turns on one thread, while the rest, whose holds are never overdue, run beside them.
   */
  private void runAll(List<RandomSequence> sequences) throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(THREADS);
        ExecutorService oneAtATime = Executors.newSingleThreadExecutor()) {
      List<Future<?>> running = new ArrayList<>();
      for (RandomSequence sequence : sequences) {
        ExecutorService executor = sequence.makesHoldsOverdue() ? oneAtATime : threads;
        running.add(executor.submit(() -> run(sequence)));
      }
      for (Future<?> each : running) {
        each.get();
      }
    }
    if (failure.get() != null) {
      throw new AssertionError(failure.get().getMessage(), failure.get().getCause());
    }
  }

  /** Does nothing once a sequence has failed. */
  private void run(RandomSequence sequence) {
    if (failure.get() != null) {
      return;
    }
    try {
      sequence.run();
      if (finished.incrementAndGet() % RECONCILE_EVERY == 0) {
        // Other sequences are still writing; reconciliation reads one consistent snapshot.
        ReconciliationReport report = reconciliation.reconcile();
        assertThat(report.isClean()).as("reconciliation during the run: %s", report).isTrue();
      }
    } catch (Throwable problem) {
      String message =
          "Sequence seed %d failed. Rerun it with:%n  LEDGER_SEQUENCE_SEED=%d make test T=%s%n%s%n%s"
              .formatted(
                  sequence.seed(),
                  sequence.seed(),
                  getClass().getSimpleName(),
                  String.join(System.lineSeparator(), sequence.history()),
                  problem);
      System.out.println(message);
      failure.compareAndSet(null, new AssertionError(message, problem));
    }
  }

  private void assertLedgerMatches(List<LedgerModel> models, RandomSequence.Ledger ledger) {
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as("%s", report).isTrue();
    long entries = models.stream().mapToLong(m -> m.entries().size()).sum();
    assertThat(report.entriesChecked()).isEqualTo(entries);
    assertThat(count("transfers"))
        .isEqualTo(models.stream().mapToLong(m -> m.transfers().size()).sum());
    assertThat(count("holds")).isEqualTo(models.stream().mapToLong(m -> m.holds().size()).sum());
    assertThat(count("idempotency_keys"))
        .isEqualTo(models.stream().mapToLong(m -> m.storedKeys()).sum());

    long feeIncome = balanceOf(ledger.feeIncome());
    assertThat(feeIncome)
        .as("fee income")
        .isEqualTo(models.stream().mapToLong(m -> m.systemBalance(ledger.feeIncome())).sum());
    // Double entry: what customers and fee income have is exactly what funding is short.
    long customers =
        models.stream()
            .flatMap(m -> m.amounts().values().stream())
            .mapToLong(LedgerModel.Amounts::posted)
            .sum();
    assertThat(balanceOf(ledger.funding())).isEqualTo(-(customers + feeIncome));
  }

  private void assertEverythingHappened() {
    for (String kind : List.of("deposit", "transfer", "reversal", "replay", "changed request")) {
      tally.assertMoreThan(1_000, "operation " + kind);
    }
    for (String kind :
        List.of("deposit", "transfer", "reversal", "hold", "capture", "release", "refund")) {
      tally.assertMoreThan(500, "completed " + kind);
    }
    tally.assertMoreThan(200, "completed expiry");
    tally.assertMoreThan(500, "charged a fee");
    tally.assertMoreThan(500, "replayed a completion");
    tally.assertMoreThan(500, "replayed a refusal");
    for (Class<?> command :
        List.of(
            CreateHoldCommand.class,
            CaptureHoldCommand.class,
            ReleaseHoldCommand.class,
            RefundCommand.class)) {
      tally.assertMoreThan(50, "changed a " + command.getSimpleName());
    }
    for (Code code : Code.values()) {
      tally.assertMoreThan(100, "refused " + code);
    }
  }

  private long count(String table) {
    return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
  }

  private long balanceOf(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  private UUID systemAccount(String code) {
    return jdbc.sql("SELECT id FROM accounts WHERE code = :code AND currency = 'USD'")
        .param("code", code)
        .query(UUID.class)
        .single();
  }
}
