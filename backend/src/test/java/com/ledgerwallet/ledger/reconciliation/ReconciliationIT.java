package com.ledgerwallet.ledger.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.BalanceDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.CurrencyDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.RuleViolation;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.UnbalancedEntry;
import com.ledgerwallet.ledger.support.PostgresTestBase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Every test gets its own database in the shared container, so corrupted data cannot reach other
 * test classes. Data is written with raw SQL as a superuser; the service reads as the runtime role.
 */
class ReconciliationIT extends PostgresTestBase {

  private static final UUID ALICE = id(1);
  private static final UUID BOB = id(2);
  private static final UUID CAROL = id(3);
  private static final UUID DAVE = id(4);
  private static final UUID DEPOSIT = id(10);
  private static final UUID TRANSFER = id(11);
  private static final UUID MISTAKE = id(12);
  private static final UUID REVERSAL = id(13);
  private static final UUID BAD = id(20);
  private static final UUID BAD_2 = id(21);
  private static final UUID HOLD = id(30);

  // Switches off triggers and foreign keys, which would otherwise refuse most corrupted rows.
  private static final String UNGUARDED = "SET session_replication_role = replica";

  @Autowired ReconciliationService applicationService;

  private DataSource superuser;
  private DriverManagerDataSource app;
  private ReconciliationService service;
  private UUID funding;
  private UUID feeIncome;

  /** A migrated ledger with a deposit, a transfer, and a second transfer that was reversed. */
  @BeforeEach
  void createLedger() throws SQLException {
    String database = "reconciliation_" + UUID.randomUUID().toString().replace("-", "");
    try (Connection connection = superuserConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + database + " OWNER ledger_owner");
    }
    superuser = dataSource(database, SUPERUSER, SUPERUSER_PASSWORD);
    app = dataSource(database, "ledger_app", APP_PASSWORD);
    Flyway.configure()
        .dataSource(dataSource(database, "ledger_owner", OWNER_PASSWORD))
        .load()
        .migrate();
    service = new ReconciliationService(app);

    execute(superuser, customer(ALICE), balanceRow(ALICE), customer(BOB), balanceRow(BOB));
    funding = systemAccount("TEST_FUNDING");
    feeIncome = systemAccount("FEE_INCOME");
    execute(
        superuser,
        entry(DEPOSIT, "DEPOSIT", null),
        posting(DEPOSIT, funding, "DEBIT", 500),
        posting(DEPOSIT, ALICE, "CREDIT", 500),
        addToBalance(funding, -500),
        addToBalance(ALICE, 500));
    execute(
        superuser,
        entry(TRANSFER, "TRANSFER", null),
        posting(TRANSFER, ALICE, "DEBIT", 200),
        posting(TRANSFER, BOB, "CREDIT", 200),
        transfer(TRANSFER, ALICE, BOB, 200),
        addToBalance(ALICE, -200),
        addToBalance(BOB, 200));
    // These two cancel out, so the balances do not change.
    execute(
        superuser,
        entry(MISTAKE, "TRANSFER", null),
        posting(MISTAKE, ALICE, "DEBIT", 50),
        posting(MISTAKE, BOB, "CREDIT", 50),
        transfer(MISTAKE, ALICE, BOB, 50));
    execute(
        superuser,
        entry(REVERSAL, "REVERSAL", MISTAKE),
        posting(REVERSAL, BOB, "DEBIT", 50),
        posting(REVERSAL, ALICE, "CREDIT", 50));
  }

  @Test
  void aCleanLedgerHasNoDifferences() {
    ReconciliationReport report = service.reconcile();

    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.accountsChecked()).isEqualTo(4);
    assertThat(report.entriesChecked()).isEqualTo(4);
  }

  @Test
  void theApplicationProvidesTheService() {
    // The shared database holds other tests' raw rows, so only that it runs is checked here.
    assertThat(applicationService.reconcile().accountsChecked()).isPositive();
  }

  /** A request gives up on the database after a while. Reading a large ledger may take longer. */
  @Test
  void aSlowRunIsNotCutOffByTheLimitForRequests() throws Exception {
    HikariConfig settings = new HikariConfig();
    settings.setJdbcUrl(app.getUrl() + "?socketTimeout=1");
    settings.setUsername(app.getUsername());
    settings.setPassword(app.getPassword());
    settings.setMaximumPoolSize(1);
    try (HikariDataSource pool = new HikariDataSource(settings);
        ExecutorService thread = Executors.newSingleThreadExecutor();
        Connection blocker = superuser.getConnection();
        Statement lock = blocker.createStatement()) {
      blocker.setAutoCommit(false);
      lock.execute("LOCK TABLE postings"); // the run cannot read it until this ends

      Future<ReconciliationReport> run =
          thread.submit(() -> new ReconciliationService(pool).reconcile());
      assertThatThrownBy(() -> run.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
      blocker.rollback();

      assertThat(run.get(30, TimeUnit.SECONDS).isClean()).isTrue();
      try (Connection next = pool.getConnection()) {
        assertThat(next.getNetworkTimeout()).as("the limit for the next user").isEqualTo(1_000);
      }
    }
  }

  @Test
  void aCorruptedBalanceIsReportedExactlyAndNotCorrected() throws SQLException {
    execute(superuser, addToBalance(ALICE, 7));

    ReconciliationReport report = service.reconcile();

    assertThat(report.isClean()).isFalse();
    assertThat(report.balanceDifferences())
        .containsExactly(new BalanceDifference(ALICE, "USD", number(307), number(300)));
    assertThat(report.balanceDifferences().getFirst().difference()).isEqualTo(number(7));
    assertThat(report.currencyDifferences())
        .containsExactly(new CurrencyDifference("USD", number(800), number(800), number(7)));
    assertThat(
            JdbcClient.create(superuser)
                .sql("SELECT balance_minor FROM account_balances WHERE account_id = ?")
                .param(ALICE)
                .query(Long.class)
                .single())
        .isEqualTo(307);
    assertThat(service.reconcile()).isEqualTo(report);
  }

  @Test
  void accountsWithoutABalanceRowAreReported() throws SQLException {
    execute(
        superuser,
        customer(CAROL),
        customer(DAVE),
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 40),
        posting(BAD, CAROL, "CREDIT", 40),
        addToBalance(ALICE, -40));

    ReconciliationReport report = service.reconcile();

    assertThat(report.balanceDifferences())
        .containsExactly(
            new BalanceDifference(CAROL, "USD", null, number(40)),
            new BalanceDifference(DAVE, "USD", null, number(0)));
    assertThat(report.balanceDifferences().getFirst().difference()).isEqualTo(number(-40));
  }

  @Test
  void totalsBeyondBigintAreReportedInFull() throws SQLException {
    execute(
        superuser,
        addToBalance(ALICE, Long.MAX_VALUE - 300),
        addToBalance(BOB, Long.MAX_VALUE - 200));
    BigInteger max = number(Long.MAX_VALUE);

    // Alice and Bob each hold the largest bigint; the funding account holds -500.
    assertThat(service.reconcile().currencyDifferences())
        .containsExactly(
            new CurrencyDifference(
                "USD", number(800), number(800), max.add(max).subtract(number(500))));
  }

  @Test
  void unbalancedAndShortEntriesAreReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 10),
        posting(BAD, BOB, "CREDIT", 9),
        entry(BAD_2, "DEPOSIT", null));

    ReconciliationReport report = service.reconcile();

    assertThat(report.unbalancedEntries())
        .containsExactly(
            new UnbalancedEntry(BAD, 2, number(10), number(9)),
            new UnbalancedEntry(BAD_2, 0, number(0), number(0)));
    assertThat(report.currencyDifferences())
        .containsExactly(new CurrencyDifference("USD", number(810), number(809), number(0)));
  }

  @Test
  void anEntryWithOnePostingIsReported() throws SQLException {
    execute(superuser, UNGUARDED, entry(BAD, "DEPOSIT", null), posting(BAD, ALICE, "DEBIT", 10));

    assertThat(service.reconcile().unbalancedEntries())
        .containsExactly(new UnbalancedEntry(BAD, 1, number(10), number(0)));
  }

  // The entry always moves 30 from Alice to Bob; each row disagrees with it in one way.
  @ParameterizedTest
  @CsvSource({
    "TRANSFER, 1, 2, 31, USD", // amount
    "TRANSFER, 3, 2, 30, USD", // sender
    "TRANSFER, 1, 3, 30, USD", // recipient
    "TRANSFER, 2, 1, 30, USD", // direction
    "TRANSFER, 1, 2, 30, EUR" // currency
  })
  void aTransferRowThatDisagreesWithItsPostingsIsReported(
      String type, int from, int to, long amount, String currency) throws SQLException {
    execute(
        superuser,
        // Needed only for the currency case, which a foreign key would otherwise refuse.
        UNGUARDED,
        customer(CAROL),
        entry(BAD, type, null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        transfer(BAD, id(from), id(to), amount).replace("'USD'", "'" + currency + "'"));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.TRANSFER_MISMATCHES_POSTINGS, BAD));
  }

  @Test
  void aDepositTakenFromACustomerIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.DEPOSIT_NOT_FROM_FUNDING, BAD));
  }

  @Test
  void aTransferRowOnADepositEntryIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        transfer(BAD, ALICE, BOB, 30));

    assertThat(service.reconcile().ruleViolations())
        .contains(new RuleViolation(Rule.TRANSFER_MISMATCHES_POSTINGS, BAD));
  }

  @Test
  void aCompletedResultWithNoEntryIsReported() throws SQLException {
    execute(superuser, storedResult(BAD));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.RESULT_WITHOUT_ENTRY, BAD));
  }

  @Test
  void entriesWithoutExactlyOneStoredResultAreReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "TRANSFER", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        transfer(BAD, ALICE, BOB, 30));
    execute(superuser, storedResult(TRANSFER)); // a second key that claims the same entry

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(
            new RuleViolation(Rule.ENTRY_WITHOUT_ONE_RESULT, TRANSFER),
            new RuleViolation(Rule.ENTRY_WITHOUT_ONE_RESULT, BAD));
  }

  @Test
  void aTransferEntryWithExtraPostingsIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "TRANSFER", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        posting(BAD, ALICE, "DEBIT", 1),
        posting(BAD, BOB, "CREDIT", 1),
        transfer(BAD, ALICE, BOB, 30));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.TRANSFER_MISMATCHES_POSTINGS, BAD));
  }

  @Test
  void aTransferEntryWithoutATransferRowIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "TRANSFER", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.TRANSFER_ENTRY_WITHOUT_TRANSFER, BAD));
  }

  // The original moved 200 from Alice to Bob, so its mirror debits Bob 200 and credits Alice 200.
  @ParameterizedTest
  @CsvSource({
    "2, 1, 199", // amount
    "1, 2, 200", // not flipped
    "2, 3, 200" // wrong account
  })
  void aReversalThatIsNotTheMirrorOfItsOriginalIsReported(int debit, int credit, long amount)
      throws SQLException {
    execute(
        superuser,
        customer(CAROL),
        entry(BAD, "REVERSAL", TRANSFER),
        posting(BAD, id(debit), "DEBIT", amount),
        posting(BAD, id(credit), "CREDIT", amount));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.REVERSAL_NOT_MIRROR, BAD));
  }

  @Test
  void aReversalOfAReversalIsReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD, "REVERSAL", REVERSAL),
        posting(BAD, ALICE, "DEBIT", 50),
        posting(BAD, BOB, "CREDIT", 50));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.REVERSAL_OF_IRREVERSIBLE, BAD));
  }

  // Held amounts

  @Test
  void aHeldAmountThatIsNotTheActiveHoldsIsReportedWithBothNumbers() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        hold(HOLD, ALICE, BOB, 40),
        holdResult(HOLD, "ACTIVE"),
        addToHeld(ALICE, 47),
        // Bob's finished hold no longer counts, but his balance still says it does.
        finishedHold(id(31), BOB, ALICE, 60, "RELEASED", null, null),
        holdResult(id(31), "ACTIVE"),
        holdResult(id(31), "RELEASED"),
        addToHeld(BOB, 60));

    ReconciliationReport report = service.reconcile();

    assertThat(report.isClean()).isFalse();
    assertThat(report.heldDifferences())
        .containsExactly(
            new BalanceDifference(ALICE, "USD", number(47), number(40)),
            new BalanceDifference(BOB, "USD", number(60), number(0)));
    assertThat(report.balanceDifferences()).isEmpty();
    assertThat(report.currencyDifferences()).isEmpty();
    assertThat(report.unbalancedEntries()).isEmpty();
    assertThat(report.ruleViolations()).isEmpty();
  }

  @Test
  void anOverdueHoldThatIsStillActiveIsNotADifference() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        hold(HOLD, ALICE, BOB, 40),
        "UPDATE holds SET created_at = created_at - interval '30 days',"
            + " expires_at = expires_at - interval '30 days'",
        holdResult(HOLD, "ACTIVE"),
        addToHeld(ALICE, 40));

    ReconciliationReport report = service.reconcile();

    assertThat(report.isClean()).as(report.toString()).isTrue();
  }

  // Stored results

  @Test
  void aHoldResultWithNoHoldIsReported() throws SQLException {
    execute(superuser, holdResult(HOLD, "ACTIVE"));

    assertOnly(Rule.RESULT_WITHOUT_ENTRY, HOLD);
  }

  @Test
  void aSuccessThatNamesNothingIsReportedByItsCaller() throws SQLException {
    execute(superuser, storedResult("'code', NULL").replace("uuidv7()", "'" + ALICE + "'"));

    assertOnly(Rule.RESULT_WITHOUT_ENTRY, ALICE);
  }

  @Test
  void aFeeResultWithNoEntryIsReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "DEPOSIT", null),
        move(BAD, funding, ALICE, 10),
        resultWithFee(BAD, BAD_2));

    assertOnly(Rule.RESULT_WITHOUT_ENTRY, BAD_2);
  }

  @Test
  void aResultThatClaimsAnotherTransfersFeeIsReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "DEPOSIT", null),
        move(BAD, funding, ALICE, 10),
        entryWithoutResult(BAD_2, "FEE", null),
        move(BAD_2, ALICE, feeIncome, 3),
        fee(BAD_2, TRANSFER),
        resultWithFee(BAD, BAD_2));

    assertOnly(Rule.FEE_CLAIMED_BY_ANOTHER_TRANSFER, BAD_2);
  }

  @Test
  void aFeeResultThatNamesAnotherKindOfEntryIsReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "DEPOSIT", null),
        move(BAD, funding, ALICE, 10),
        entryWithoutResult(BAD_2, "DEPOSIT", null),
        move(BAD_2, funding, ALICE, 10),
        resultWithFee(BAD, BAD_2));

    assertOnly(Rule.RESULT_WITHOUT_ENTRY, BAD_2);
  }

  @Test
  void aFeeThatTheTransfersResultDoesNotMentionIsReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "FEE", null),
        move(BAD, ALICE, feeIncome, 3),
        fee(BAD, TRANSFER));

    assertOnly(Rule.ENTRY_WITHOUT_ONE_RESULT, BAD);
  }

  @Test
  void aFeeThatTwoResultsMentionIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "FEE", null),
        move(BAD, ALICE, feeIncome, 3),
        fee(BAD, TRANSFER),
        entryWithoutResult(BAD_2, "DEPOSIT", null),
        move(BAD_2, funding, ALICE, 10),
        resultWithFee(BAD_2, BAD));

    // The second claim is also by the wrong entry: a deposit has no fee.
    assertThat(service.reconcile().ruleViolations())
        .containsExactly(
            new RuleViolation(Rule.FEE_CLAIMED_BY_ANOTHER_TRANSFER, BAD),
            new RuleViolation(Rule.ENTRY_WITHOUT_ONE_RESULT, BAD));
  }

  @Test
  void anEntryWhoseOnlyResultSaysItWasRefusedIsReported() throws SQLException {
    execute(
        superuser,
        entryWithoutResult(BAD, "DEPOSIT", null),
        move(BAD, funding, ALICE, 10),
        storedResult("'code', 'INVALID_AMOUNT', 'entryId', '%s'".formatted(BAD)));

    assertOnly(Rule.ENTRY_WITHOUT_ONE_RESULT, BAD);
  }

  @ParameterizedTest
  @CsvSource({
    "ACTIVE, 0, 0, 0", // nobody was told about it
    "ACTIVE, 2, 0, 0", // two requests claim it
    "ACTIVE, 1, 1, 0", // someone was told it was released
    "RELEASED, 1, 0, 0",
    "RELEASED, 1, 2, 0",
    "RELEASED, 0, 1, 0",
    "EXPIRED, 1, 1, 0",
    "EXPIRED, 1, 0, 1" // nobody requests an expiry
  })
  void aHoldWhoseResultsDoNotFitItIsReported(String status, int created, int released, int expired)
      throws SQLException {
    List<String> sql = new ArrayList<>(List.of(UNGUARDED));
    if (status.equals("ACTIVE")) {
      sql.add(hold(HOLD, ALICE, BOB, 40));
      sql.add(addToHeld(ALICE, 40));
    } else {
      sql.add(finishedHold(HOLD, ALICE, BOB, 40, status, null, null));
    }
    sql.addAll(Collections.nCopies(created, holdResult(HOLD, "ACTIVE")));
    sql.addAll(Collections.nCopies(released, holdResult(HOLD, "RELEASED")));
    sql.addAll(Collections.nCopies(expired, holdResult(HOLD, "EXPIRED")));
    execute(superuser, sql.toArray(String[]::new));

    assertOnly(Rule.HOLD_WITHOUT_ITS_RESULTS, HOLD);
  }

  // Captures

  // The entry always moves 30 from Alice to Bob; each hold disagrees with it in one way.
  @ParameterizedTest
  @CsvSource({
    "1, 2, 31", // amount
    "3, 2, 30", // payer
    "1, 3, 30", // payee
    "2, 1, 30" // direction
  })
  void aCaptureThatDisagreesWithItsHoldIsReported(int payer, int payee, long captured)
      throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        customer(CAROL),
        balanceRow(CAROL),
        entry(BAD, "CAPTURE", null),
        move(BAD, ALICE, BOB, 30),
        finishedHold(HOLD, id(payer), id(payee), 40, "CAPTURED", captured, BAD),
        holdResult(HOLD, "ACTIVE"));

    assertOnly(Rule.CAPTURE_MISMATCHES_HOLD, BAD);
  }

  @Test
  void aCaptureWhoseHoldIsNotCapturedIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "CAPTURE", null),
        move(BAD, ALICE, BOB, 30),
        hold(HOLD, ALICE, BOB, 30),
        holdResult(HOLD, "ACTIVE"),
        addToHeld(ALICE, 30));

    assertOnly(Rule.CAPTURE_MISMATCHES_HOLD, BAD);
  }

  @Test
  void aCaptureWithExtraPostingsIsReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD, "CAPTURE", null),
        move(BAD, ALICE, BOB, 30),
        move(BAD, ALICE, BOB, 1),
        finishedHold(HOLD, ALICE, BOB, 40, "CAPTURED", 30L, BAD),
        holdResult(HOLD, "ACTIVE"));

    assertOnly(Rule.CAPTURE_MISMATCHES_HOLD, BAD);
  }

  @Test
  void aHoldCapturedByAnotherKindOfEntryIsReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        finishedHold(HOLD, ALICE, BOB, 200, "CAPTURED", 200L, TRANSFER),
        holdResult(HOLD, "ACTIVE"));

    assertOnly(Rule.CAPTURE_MISMATCHES_HOLD, TRANSFER);
  }

  // Refunds. The transfer moved 200 from Alice to Bob, so a refund debits Bob and credits Alice.

  @ParameterizedTest
  @CsvSource({
    "2, 1, 29", // amount
    "1, 2, 30", // not flipped
    "3, 1, 30", // wrong payer
    "2, 3, 30" // wrong payee
  })
  void aRefundThatDoesNotFitItsTransferIsReported(int from, int to, long amount)
      throws SQLException {
    execute(
        superuser,
        customer(CAROL),
        balanceRow(CAROL),
        // So that Carol has something to pay with.
        entry(BAD_2, "DEPOSIT", null),
        move(BAD_2, funding, CAROL, 50),
        entry(BAD, "REFUND", null),
        move(BAD, id(from), id(to), amount),
        refund(BAD, TRANSFER, 30));

    assertOnly(Rule.REFUND_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aRefundEntryWithoutARefundRowIsReported() throws SQLException {
    execute(superuser, entry(BAD, "REFUND", null), move(BAD, BOB, ALICE, 30));

    assertOnly(Rule.REFUND_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aRefundWithExtraPostingsIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "REFUND", null),
        move(BAD, BOB, ALICE, 30),
        move(BAD, BOB, ALICE, 1),
        refund(BAD, TRANSFER, 30));

    assertOnly(Rule.REFUND_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aRefundRowOnAnotherKindOfEntryIsReported() throws SQLException {
    execute(superuser, UNGUARDED, refund(DEPOSIT, TRANSFER, 30));

    assertOnly(Rule.REFUND_MISMATCHES_TRANSFER, DEPOSIT);
  }

  @Test
  void refundsOfMoreThanTheTransferAreReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD, "REFUND", null),
        move(BAD, BOB, ALICE, 150),
        refund(BAD, TRANSFER, 150));
    assertThat(service.reconcile().isClean()).isTrue();

    execute(
        superuser,
        UNGUARDED,
        entry(id(22), "DEPOSIT", null),
        move(id(22), funding, BOB, 1),
        entry(BAD_2, "REFUND", null),
        move(BAD_2, BOB, ALICE, 51),
        refund(BAD_2, TRANSFER, 51));

    assertOnly(Rule.REFUNDS_EXCEED_TRANSFER, TRANSFER);
  }

  @Test
  void aTransferBothRefundedAndReversedIsReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD, "REFUND", null),
        move(BAD, BOB, ALICE, 20),
        refund(BAD, MISTAKE, 20));

    assertOnly(Rule.TRANSFER_REFUNDED_AND_REVERSED, MISTAKE);
  }

  @Test
  void aReversalOfARefundIsReported() throws SQLException {
    execute(
        superuser,
        UNGUARDED,
        entry(BAD_2, "REFUND", null),
        move(BAD_2, BOB, ALICE, 20),
        refund(BAD_2, TRANSFER, 20),
        entry(BAD, "REVERSAL", BAD_2),
        move(BAD, ALICE, BOB, 20));

    assertOnly(Rule.REVERSAL_OF_IRREVERSIBLE, BAD);
  }

  // Fees. Alice sent the transfer, so she pays, and only FEE_INCOME receives.

  @Test
  void aFeeEntryWithoutATransferIsReported() throws SQLException {
    execute(superuser, entry(BAD, "FEE", null), move(BAD, ALICE, feeIncome, 3));

    assertOnly(Rule.FEE_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aFeeChargedToTheRecipientIsReported() throws SQLException {
    execute(superuser, entry(BAD, "FEE", null), move(BAD, BOB, feeIncome, 3), fee(BAD, TRANSFER));

    assertOnly(Rule.FEE_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aFeePaidToACustomerIsReported() throws SQLException {
    execute(superuser, entry(BAD, "FEE", null), move(BAD, ALICE, BOB, 3), fee(BAD, TRANSFER));

    assertOnly(Rule.FEE_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aFeeWithExtraPostingsIsReported() throws SQLException {
    execute(
        superuser,
        entry(BAD, "FEE", null),
        move(BAD, ALICE, feeIncome, 3),
        move(BAD, ALICE, feeIncome, 1),
        fee(BAD, TRANSFER));

    assertOnly(Rule.FEE_MISMATCHES_TRANSFER, BAD);
  }

  @Test
  void aFeeRowOnAnotherKindOfEntryIsReported() throws SQLException {
    execute(superuser, UNGUARDED, fee(DEPOSIT, TRANSFER));

    assertOnly(Rule.FEE_MISMATCHES_TRANSFER, DEPOSIT);
  }

  @Test
  void aTransferCommittedDuringTheRunIsNotSeen() {
    AtomicInteger statements = new AtomicInteger();
    Runnable commitATransfer =
        () -> {
          try {
            // As a superuser, because the runtime role cannot insert a key with its result in one
            // go.
            execute(
                superuser,
                entry(BAD, "TRANSFER", null),
                posting(BAD, ALICE, "DEBIT", 25),
                posting(BAD, BOB, "CREDIT", 25),
                transfer(BAD, ALICE, BOB, 25),
                addToBalance(ALICE, -25),
                addToBalance(BOB, 25));
          } catch (SQLException e) {
            throw new IllegalStateException(e);
          }
        };
    // Commits just before the run's second query, after the first one has fixed the snapshot.
    DataSource interrupted = beforeSecondStatement(app, statements, commitATransfer);

    ReconciliationReport during = new ReconciliationService(interrupted).reconcile();

    assertThat(statements.get()).isGreaterThan(2);
    assertThat(during.isClean()).as(during.toString()).isTrue();
    assertThat(during.entriesChecked()).isEqualTo(4);
    ReconciliationReport after = service.reconcile();
    assertThat(after.isClean()).as(after.toString()).isTrue();
    assertThat(after.entriesChecked()).isEqualTo(5);
  }

  /** The run reports this one violation and no difference of any other kind. */
  private void assertOnly(Rule rule, UUID id) {
    ReconciliationReport report = service.reconcile();
    assertThat(report)
        .isEqualTo(
            new ReconciliationReport(
                report.accountsChecked(),
                report.entriesChecked(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(new RuleViolation(rule, id))));
  }

  private UUID systemAccount(String code) {
    return JdbcClient.create(superuser)
        .sql("SELECT id FROM accounts WHERE code = ?")
        .param(code)
        .query(UUID.class)
        .single();
  }

  private static DataSource beforeSecondStatement(
      DataSource target, AtomicInteger statements, Runnable action) {
    return new DelegatingDataSource(target) {
      @Override
      public Connection getConnection() throws SQLException {
        Connection real = super.getConnection();
        return (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                  boolean isStatement =
                      method.getName().equals("prepareStatement")
                          || method.getName().equals("createStatement");
                  if (isStatement && statements.incrementAndGet() == 2) {
                    action.run();
                  }
                  try {
                    return method.invoke(real, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
      }
    };
  }

  private static DriverManagerDataSource dataSource(String database, String user, String password) {
    String url =
        "jdbc:postgresql://"
            + POSTGRES.getHost()
            + ":"
            + POSTGRES.getMappedPort(5432)
            + "/"
            + database;
    return new DriverManagerDataSource(url, user, password);
  }

  /** Runs the statements on one connection, in one transaction. */
  private static void execute(DataSource dataSource, String... sql) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      for (String each : sql) {
        statement.execute(each);
      }
      connection.commit();
    }
  }

  private static UUID id(int number) {
    return new UUID(0, number);
  }

  private static BigInteger number(long value) {
    return BigInteger.valueOf(value);
  }

  private static String customer(UUID account) {
    return "INSERT INTO accounts (id, owner_id, kind, currency)"
        + " VALUES ('%s', uuidv7(), 'CUSTOMER', 'USD')".formatted(account);
  }

  private static String balanceRow(UUID account) {
    return "INSERT INTO account_balances (account_id, currency) VALUES ('%s', 'USD')"
        .formatted(account);
  }

  private static String addToBalance(UUID account, long delta) {
    return ("UPDATE account_balances SET balance_minor = balance_minor + %d"
            + " WHERE account_id = '%s'")
        .formatted(delta, account);
  }

  /** An entry and the stored result that belongs to it, as one statement. */
  private static String entry(UUID entry, String type, UUID reverses) {
    return "WITH stored AS (%s) %s"
        .formatted(storedResult(entry), entryWithoutResult(entry, type, reverses));
  }

  private static String storedResult(UUID entry) {
    return storedResult("'entryId', '%s'".formatted(entry));
  }

  private static String resultWithFee(UUID entry, UUID feeEntry) {
    return storedResult("'entryId', '%s', 'feeEntryId', '%s'".formatted(entry, feeEntry));
  }

  private static String holdResult(UUID hold, String status) {
    return storedResult("'holdId', '%s', 'holdStatus', '%s'".formatted(hold, status));
  }

  /** A stored result with only these JSON keys and values. A missing key reads as null. */
  private static String storedResult(String keysAndValues) {
    return ("INSERT INTO idempotency_keys"
            + " (caller_id, idempotency_key, operation, request_hash, result)"
            + " VALUES (uuidv7(), 'test', 'TEST', sha256('test'), jsonb_build_object(%s))")
        .formatted(keysAndValues);
  }

  private static String entryWithoutResult(UUID entry, String type, UUID reverses) {
    return "INSERT INTO journal_entries (id, type, currency, reverses_entry_id)"
        + " VALUES ('%s', '%s', 'USD', %s)"
            .formatted(entry, type, reverses == null ? "NULL" : "'" + reverses + "'");
  }

  private static String posting(UUID entry, UUID account, String direction, long amount) {
    return "INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)"
        + " VALUES ('%s', '%s', '%s', %d, 'USD')".formatted(entry, account, direction, amount);
  }

  private static String transfer(UUID entry, UUID from, UUID to, long amount) {
    return ("INSERT INTO transfers"
            + " (from_account_id, to_account_id, amount_minor, currency, status, entry_id)"
            + " VALUES ('%s', '%s', %d, 'USD', 'COMPLETED', '%s')")
        .formatted(from, to, amount, entry);
  }

  /** Both postings and both balances, as one string of statements. */
  private static String move(UUID entry, UUID from, UUID to, long amount) {
    return String.join(
        ";",
        posting(entry, from, "DEBIT", amount),
        posting(entry, to, "CREDIT", amount),
        addToBalance(from, -amount),
        addToBalance(to, amount));
  }

  private static String addToHeld(UUID account, long delta) {
    return "UPDATE account_balances SET held_minor = held_minor + %d WHERE account_id = '%s'"
        .formatted(delta, account);
  }

  private static String hold(UUID hold, UUID payer, UUID payee, long amount) {
    return ("INSERT INTO holds"
            + " (id, payer_account_id, payee_account_id, amount_minor, currency, expires_at)"
            + " VALUES ('%s', '%s', '%s', %d, 'USD', now() + interval '7 days')")
        .formatted(hold, payer, payee, amount);
  }

  /** Needs {@link #UNGUARDED}: a trigger makes every hold start ACTIVE. */
  private static String finishedHold(
      UUID hold, UUID payer, UUID payee, long amount, String status, Long captured, UUID entry) {
    return ("INSERT INTO holds (id, payer_account_id, payee_account_id, amount_minor, currency,"
            + " expires_at, status, captured_minor, capture_entry_id, finished_at)"
            + " VALUES ('%s', '%s', '%s', %d, 'USD', now() + interval '7 days', '%s', %s, %s,"
            + " now())")
        .formatted(
            hold,
            payer,
            payee,
            amount,
            status,
            captured,
            entry == null ? "NULL" : "'" + entry + "'");
  }

  private static String refund(UUID entry, UUID transferEntry, long amount) {
    return ("INSERT INTO refunds (transfer_id, entry_id, amount_minor, currency)"
            + " SELECT id, '%s', %d, 'USD' FROM transfers WHERE entry_id = '%s'")
        .formatted(entry, amount, transferEntry);
  }

  private static String fee(UUID entry, UUID transferEntry) {
    return ("INSERT INTO transfer_fees (transfer_id, entry_id, currency)"
            + " SELECT id, '%s', 'USD' FROM transfers WHERE entry_id = '%s'")
        .formatted(entry, transferEntry);
  }
}
