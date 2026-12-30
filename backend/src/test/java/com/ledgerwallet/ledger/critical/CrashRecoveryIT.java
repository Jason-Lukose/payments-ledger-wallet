package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.ledgerwallet.ledger.critical.CrashingTransferProcess.Point;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PLAN.md task 17: a separate Java process running the real application is killed with SIGKILL in
 * the middle of a transfer. Afterwards the transfer is recorded completely or not at all, and
 * sending the same key again ends with exactly one transfer.
 *
 * <p>This kills the application, not PostgreSQL. The random delays can be replayed with {@code
 * -Dcrash.seed=N}, although the timing of the two processes still varies between runs.
 */
class CrashRecoveryIT extends OwnDatabaseTestBase {

  private static final long FUNDED = 1_000;
  private static final long AMOUNT = 250;
  private static final int AT_ONCE = 4;
  private static final int RANDOM_ROUNDS = 20;
  private static final int MAX_OFFSET_MICROS = 1_500;
  private static final int KILLED_BY_SIGKILL = 128 + 9;
  private static final Duration PATIENCE = Duration.ofSeconds(60);

  @Autowired AccountService accountService;
  @Autowired TransferService transferService;
  @Autowired ReconciliationService reconciliation;

  /**
   * {@code offsetMicros} shifts the kill against the COMMIT in the random rounds: below zero the
   * child pauses that long before sending it, above zero the parent pauses before killing.
   */
  private record Scenario(String name, Point point, long offsetMicros, TransferCommand command) {

    /** Identifies the child's connections in pg_stat_activity. */
    String applicationName() {
      return "crash-" + command.idempotencyKey();
    }

    /** Also the advisory lock that holds this scenario's COMMIT open. */
    long lockId() {
      return command.fromAccountId().getLeastSignificantBits();
    }
  }

  /** Everything the database holds about one transfer. */
  private record Footprint(
      List<String> storedResults,
      List<UUID> entries,
      long postings,
      List<UUID> transfers,
      long fromBalance,
      long toBalance) {

    boolean isNothing() {
      return storedResults.isEmpty()
          && entries.isEmpty()
          && postings == 0
          && transfers.isEmpty()
          && fromBalance == FUNDED
          && toBalance == 0;
    }

    boolean isEverything() {
      return entries.size() == 1
          && transfers.size() == 1
          && storedResults.equals(List.of(entries.getFirst() + "/" + transfers.getFirst()))
          && postings == 2
          && fromBalance == FUNDED - AMOUNT
          && toBalance == AMOUNT;
    }
  }

  /** One backend belonging to the child, as PostgreSQL sees it. */
  private record Backend(String state, String query, String waitEvent) {}

  @TestFactory
  Stream<DynamicTest> killedProcessLeavesAllOrNothing() throws SQLException {
    long seed = Long.getLong("crash.seed", System.nanoTime());
    System.out.println("CrashRecoveryIT seed " + seed);
    Random random = new Random(seed);

    // Accounts are opened and funded, and the trigger installed, before anything runs concurrently.
    List<Scenario> scenarios = new ArrayList<>();
    for (Point point : Point.values()) {
      if (point == Point.AROUND_COMMIT) {
        for (int round = 1; round <= RANDOM_ROUNDS; round++) {
          long offset = random.nextInt(-MAX_OFFSET_MICROS, MAX_OFFSET_MICROS + 1);
          scenarios.add(scenario(point + " round " + round, point, offset));
        }
      } else {
        scenarios.add(scenario(point.name(), point, 0));
      }
    }
    scenarios.stream()
        .filter(s -> s.point() == Point.DURING_COMMIT)
        .forEach(CrashRecoveryIT::installCommitBrake);

    ExecutorService pool = Executors.newFixedThreadPool(AT_ONCE);
    List<DynamicTest> tests = new ArrayList<>();
    for (Scenario scenario : scenarios) {
      Future<?> run =
          pool.submit(() -> {
            crashAndRecover(scenario);
            return null;
          });
      tests.add(
          dynamicTest(scenario.name(), () -> run.get(3 * PATIENCE.toSeconds(), TimeUnit.SECONDS)));
    }
    tests.add(
        dynamicTest(
            "the whole ledger reconciles with one deposit and one transfer per kill",
            () -> {
              ReconciliationReport report = reconciliation.reconcile();
              assertThat(report.isClean()).as("%s", report).isTrue();
              assertThat(report.entriesChecked()).isEqualTo(2L * scenarios.size());
            }));
    return tests.stream().onClose(pool::close);
  }

  private void crashAndRecover(Scenario scenario) throws Exception {
    Footprint before;
    List<Backend> atTheKill;
    boolean visibleAtTheKill;
    try (Connection commitBrake = ownerConnection();
        Child child = new Child(scenario)) {
      if (scenario.point() == Point.DURING_COMMIT) {
        query(commitBrake, "SELECT pg_advisory_lock(?)", row -> "", scenario.lockId());
      }
      child.start();
      child.awaitCrashPoint();

      if (scenario.point() == Point.DURING_COMMIT) {
        await(
            "COMMIT to be waiting inside PostgreSQL",
            child,
            () -> backends(scenario).stream().anyMatch(b -> "advisory".equals(b.waitEvent())));
      }
      if (scenario.point() == Point.AROUND_COMMIT) {
        // No queries first: one takes longer than the commit, so every kill would land after it.
        Thread.sleep(Duration.ofNanos(Math.max(0, scenario.offsetMicros()) * 1_000));
        atTheKill = List.of();
        visibleAtTheKill = false;
      } else {
        atTheKill = backends(scenario);
        visibleAtTheKill = !footprint(scenario).isNothing();
      }
      child.kill();

      if (scenario.point() == Point.DURING_COMMIT) {
        // The process is dead and its COMMIT is still undecided. Only now let it finish.
        assertThat(backends(scenario)).extracting(Backend::waitEvent).contains("advisory");
        assertThat(footprint(scenario).isNothing()).as("committed while held").isTrue();
        query(commitBrake, "SELECT pg_advisory_unlock(?)", row -> "", scenario.lockId());
      }
      await(
          "PostgreSQL to drop the dead process's connections",
          child,
          () -> backends(scenario).isEmpty());
      before = footprint(scenario);
    }

    boolean committed = before.isEverything();
    System.out.printf(
        "CrashRecoveryIT %-26s offset=%+5dus exit=137 after-kill=%s%n",
        scenario.name(),
        scenario.offsetMicros(),
        committed ? "EVERYTHING" : before.isNothing() ? "NOTHING" : "PARTIAL " + before);
    assertThat(committed || before.isNothing())
        .as("%s left part of a transfer behind: %s", scenario.name(), before)
        .isTrue();
    assertPositionAndOutcome(scenario.point(), atTheKill, visibleAtTheKill, committed);

    // The client never got an answer, so it sends the same command with the same key again.
    TransferCommand command = scenario.command();
    MoneyResult retried = transferService.transfer(command);
    Footprint after = footprint(scenario);
    assertThat(after.isEverything()).as("after the retry: %s", after).isTrue();
    Footprint original = committed ? before : after;
    assertThat(retried)
        .isEqualTo(
            new MoneyResult.Completed(
                original.entries().getFirst(),
                original.transfers().getFirst(),
                command.fromAccountId(),
                command.toAccountId(),
                command.amount()));
    assertThat(after).isEqualTo(original);
    // Other scenarios are still running, so only cleanliness is checked here, not the count.
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as("%s", report).isTrue();
  }

  /** Where the child really was when killed, and which outcome that position must produce. */
  private static void assertPositionAndOutcome(
      Point point, List<Backend> atTheKill, boolean visibleAtTheKill, boolean committed) {
    switch (point) {
      case AFTER_IDEMPOTENCY_INSERT,
          AFTER_ENTRY_INSERT,
          AFTER_POSTINGS,
          AFTER_BALANCE_UPDATES,
          BEFORE_COMMIT -> {
        assertThat(atTheKill)
            .anySatisfy(backend -> {
              assertThat(backend.state()).isEqualTo("idle in transaction");
              assertThat(backend.query()).contains(point.lastOnServer);
            });
        assertThat(visibleAtTheKill).isFalse();
        assertThat(committed).as("killed before COMMIT, so nothing may remain").isFalse();
      }
      case DURING_COMMIT -> {
        assertThat(atTheKill)
            .anySatisfy(backend -> {
              assertThat(backend.state()).isEqualTo("active");
              assertThat(backend.query()).isEqualTo(point.lastOnServer);
            });
        assertThat(visibleAtTheKill).isFalse();
        assertThat(committed).as("PostgreSQL had the COMMIT and finishes it").isTrue();
      }
      case AFTER_COMMIT -> {
        assertThat(atTheKill)
            .noneMatch(backend -> String.valueOf(backend.state()).startsWith("idle in"));
        assertThat(atTheKill).extracting(Backend::query).contains(point.lastOnServer);
        assertThat(visibleAtTheKill).isTrue();
        assertThat(committed).isTrue();
      }
      case AROUND_COMMIT -> {
        // Either outcome is correct; all-or-nothing has already been checked.
      }
    }
  }

  private Scenario scenario(String name, Point point, long offsetMicros) {
    UUID sender = UUID.randomUUID();
    UUID from = accountService.openAccount(sender, "USD");
    UUID to = accountService.openAccount(UUID.randomUUID(), "USD");
    transferService.deposit(
        new DepositCommand(sender, UUID.randomUUID().toString(), from, usd(FUNDED)));
    TransferCommand command =
        new TransferCommand(sender, UUID.randomUUID().toString(), from, to, usd(AMOUNT));
    return new Scenario(name, point, offsetMicros, command);
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  /**
   * A deferred trigger, in this class's own database only, that makes this sender's COMMIT wait for
   * a lock the test holds. PostgreSQL is then really executing the COMMIT when the client dies.
   */
  private static void installCommitBrake(Scenario scenario) {
    try (Connection owner = ownerConnection();
        Statement statement = owner.createStatement()) {
      statement.execute(
          """
          CREATE FUNCTION test_commit_brake() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN
            PERFORM pg_advisory_xact_lock(%d);
            RETURN NULL;
          END $$;
          CREATE CONSTRAINT TRIGGER test_commit_brake AFTER INSERT ON transfers
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
            WHEN (NEW.from_account_id = '%s') EXECUTE FUNCTION test_commit_brake();
          """
              .formatted(scenario.lockId(), scenario.command().fromAccountId()));
    } catch (SQLException e) {
      throw new IllegalStateException("could not install the commit brake", e);
    }
  }

  private static Connection ownerConnection() throws SQLException {
    return DriverManager.getConnection(databaseUrl, "ledger_owner", OWNER_PASSWORD);
  }

  private interface Row<T> {
    T map(ResultSet row) throws SQLException;
  }

  private static <T> List<T> query(Connection db, String sql, Row<T> map, Object... params)
      throws SQLException {
    try (PreparedStatement statement = db.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = statement.executeQuery()) {
        List<T> result = new ArrayList<>();
        while (rows.next()) {
          result.add(map.map(rows));
        }
        return result;
      }
    }
  }

  private static List<Backend> backends(Scenario scenario) throws SQLException {
    // Other roles are not shown what a connection is running.
    try (Connection superuser = superuserConnection()) {
      return query(
          superuser,
          "SELECT state, query, wait_event FROM pg_stat_activity WHERE application_name = ?",
          row -> new Backend(row.getString(1), row.getString(2), row.getString(3)),
          scenario.applicationName());
    }
  }

  private static Footprint footprint(Scenario scenario) throws SQLException {
    TransferCommand command = scenario.command();
    UUID from = command.fromAccountId();
    UUID to = command.toAccountId();
    String theirs =
        " FROM journal_entries e JOIN postings p ON p.entry_id = e.id"
            + " WHERE e.type = 'TRANSFER' AND p.account_id IN (?, ?)";
    String balance = "SELECT balance_minor FROM account_balances WHERE account_id = ?";
    try (Connection owner = ownerConnection()) {
      return new Footprint(
          query(
              owner,
              "SELECT concat(result ->> 'entryId', '/', result ->> 'transferId')"
                  + " FROM idempotency_keys WHERE caller_id = ? AND idempotency_key = ?",
              row -> row.getString(1),
              command.callerId(),
              command.idempotencyKey()),
          query(owner, "SELECT DISTINCT e.id" + theirs, r -> r.getObject(1, UUID.class), from, to),
          query(owner, "SELECT count(*)" + theirs, row -> row.getLong(1), from, to).getFirst(),
          query(
              owner,
              "SELECT id FROM transfers WHERE from_account_id = ?",
              row -> row.getObject(1, UUID.class),
              from),
          query(owner, balance, row -> row.getLong(1), from).getFirst(),
          query(owner, balance, row -> row.getLong(1), to).getFirst());
    }
  }

  private interface Condition {
    boolean holds() throws SQLException;
  }

  private static void await(String what, Child child, Condition condition)
      throws SQLException, InterruptedException {
    long deadline = System.nanoTime() + PATIENCE.toNanos();
    while (!condition.holds()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what + child.output());
      }
      Thread.sleep(5); // only paces the polling; the database state is what is waited for
    }
  }

  /** The child JVM. Closing it always kills it. */
  private static final class Child implements AutoCloseable {

    private final Scenario scenario;
    private final CountDownLatch reachedOrEnded = new CountDownLatch(1);
    private final List<String> output = new CopyOnWriteArrayList<>();
    private volatile boolean reached;
    private Process process;

    Child(Scenario scenario) {
      this.scenario = scenario;
    }

    void start() throws IOException {
      TransferCommand command = scenario.command();
      ProcessBuilder builder =
          new ProcessBuilder(
              System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
              "-XX:TieredStopAtLevel=1",
              "-Xmx256m",
              CrashingTransferProcess.class.getName(),
              scenario.point().name(),
              command.callerId().toString(),
              command.idempotencyKey(),
              command.fromAccountId().toString(),
              command.toAccountId().toString(),
              Long.toString(command.amount().minorUnits()),
              Long.toString(Math.max(0, -scenario.offsetMicros())));
      // The environment, not the command line: the classpath is long and has spaces in it, and
      // other users of the machine can read a command line, so no password goes there.
      Map<String, String> environment = builder.environment();
      environment.put("CLASSPATH", System.getProperty("java.class.path"));
      environment.put(
          "SPRING_DATASOURCE_URL", databaseUrl + "?ApplicationName=" + scenario.applicationName());
      environment.put("LEDGER_APP_PASSWORD", APP_PASSWORD);
      environment.put("LEDGER_OWNER_PASSWORD", OWNER_PASSWORD);
      environment.put("SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE", "3");
      // So that a COMMIT held open by the test is not cancelled before the test releases it.
      environment.put("LEDGER_LOCKTIMEOUT", "60s");
      process = builder.redirectErrorStream(true).start();
      Thread.ofVirtual().start(this::readOutput);
    }

    private void readOutput() {
      try (BufferedReader lines = process.inputReader(StandardCharsets.UTF_8)) {
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
          output.add(line.replace(APP_PASSWORD, "***").replace(OWNER_PASSWORD, "***"));
          if (line.contains(CrashingTransferProcess.REACHED + scenario.point())) {
            reached = true;
            reachedOrEnded.countDown();
          }
        }
      } catch (IOException e) {
        output.add("could not read the child's output: " + e);
      } finally {
        reachedOrEnded.countDown();
      }
    }

    void awaitCrashPoint() throws InterruptedException {
      boolean inTime = reachedOrEnded.await(PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(inTime && reached)
          .as("the child never reached %s%s", scenario.point(), output())
          .isTrue();
    }

    /** SIGKILL: no shutdown hooks, no rollback, no closing of connections by the process. */
    void kill() throws InterruptedException {
      assertThat(process.isAlive()).as("the child ended by itself%s", output()).isTrue();
      process.destroyForcibly();
      assertThat(process.waitFor(PATIENCE.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
      assertThat(process.exitValue()).as("%s", output()).isEqualTo(KILLED_BY_SIGKILL);
    }

    String output() {
      return "\n--- child output ---\n" + String.join("\n", output);
    }

    @Override
    public void close() {
      if (process != null) {
        process.destroyForcibly();
      }
    }
  }
}
