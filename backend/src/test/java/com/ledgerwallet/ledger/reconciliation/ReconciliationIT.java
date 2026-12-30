package com.ledgerwallet.ledger.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.BalanceDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.CurrencyDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.Rule;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.RuleViolation;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.UnbalancedEntry;
import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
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
 * test classes. Data is written with raw SQL as the owner; the service reads as the runtime role.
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

  @Autowired ReconciliationService applicationService;

  private DataSource owner;
  private DataSource app;
  private ReconciliationService service;

  /** A migrated ledger with a deposit, a transfer, and a second transfer that was reversed. */
  @BeforeEach
  void createLedger() throws SQLException {
    String database = "reconciliation_" + UUID.randomUUID().toString().replace("-", "");
    execute(dataSource("ledger", "ledger_owner", OWNER_PASSWORD), "CREATE DATABASE " + database);
    owner = dataSource(database, "ledger_owner", OWNER_PASSWORD);
    app = dataSource(database, "ledger_app", APP_PASSWORD);
    Flyway.configure().dataSource(owner).load().migrate();
    service = new ReconciliationService(app);

    execute(owner, customer(ALICE), balanceRow(ALICE), customer(BOB), balanceRow(BOB));
    UUID funding =
        JdbcClient.create(owner)
            .sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING'")
            .query(UUID.class)
            .single();
    execute(
        owner,
        entry(DEPOSIT, "DEPOSIT", null),
        posting(DEPOSIT, funding, "DEBIT", 500),
        posting(DEPOSIT, ALICE, "CREDIT", 500),
        addToBalance(funding, -500),
        addToBalance(ALICE, 500));
    execute(
        owner,
        entry(TRANSFER, "TRANSFER", null),
        posting(TRANSFER, ALICE, "DEBIT", 200),
        posting(TRANSFER, BOB, "CREDIT", 200),
        transfer(TRANSFER, ALICE, BOB, 200),
        addToBalance(ALICE, -200),
        addToBalance(BOB, 200));
    // These two cancel out, so the balances do not change.
    execute(
        owner,
        entry(MISTAKE, "TRANSFER", null),
        posting(MISTAKE, ALICE, "DEBIT", 50),
        posting(MISTAKE, BOB, "CREDIT", 50),
        transfer(MISTAKE, ALICE, BOB, 50));
    execute(
        owner,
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

  @Test
  void aCorruptedBalanceIsReportedExactlyAndNotCorrected() throws SQLException {
    execute(owner, addToBalance(ALICE, 7));

    ReconciliationReport report = service.reconcile();

    assertThat(report.isClean()).isFalse();
    assertThat(report.balanceDifferences())
        .containsExactly(new BalanceDifference(ALICE, "USD", number(307), number(300)));
    assertThat(report.balanceDifferences().getFirst().difference()).isEqualTo(number(7));
    assertThat(report.currencyDifferences())
        .containsExactly(new CurrencyDifference("USD", number(800), number(800), number(7)));
    assertThat(
            JdbcClient.create(owner)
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
        owner,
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
        owner, addToBalance(ALICE, Long.MAX_VALUE - 300), addToBalance(BOB, Long.MAX_VALUE - 200));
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
        owner,
        "SET session_replication_role = replica",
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
    execute(
        owner,
        "SET session_replication_role = replica",
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 10));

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
        owner,
        // Needed only for the currency case, which a foreign key would otherwise refuse.
        "SET session_replication_role = replica",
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
        owner,
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.DEPOSIT_NOT_FROM_FUNDING, BAD));
  }

  @Test
  void aTransferRowOnADepositEntryIsReported() throws SQLException {
    execute(
        owner,
        entry(BAD, "DEPOSIT", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        transfer(BAD, ALICE, BOB, 30));

    assertThat(service.reconcile().ruleViolations())
        .contains(new RuleViolation(Rule.TRANSFER_MISMATCHES_POSTINGS, BAD));
  }

  @Test
  void aCompletedResultWithNoEntryIsReported() throws SQLException {
    execute(owner, storedResult(BAD));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.RESULT_WITHOUT_ENTRY, BAD));
  }

  @Test
  void entriesWithoutExactlyOneStoredResultAreReported() throws SQLException {
    execute(
        owner,
        entryWithoutResult(BAD, "TRANSFER", null),
        posting(BAD, ALICE, "DEBIT", 30),
        posting(BAD, BOB, "CREDIT", 30),
        transfer(BAD, ALICE, BOB, 30));
    execute(owner, storedResult(TRANSFER)); // a second key that claims the same entry

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(
            new RuleViolation(Rule.ENTRY_WITHOUT_ONE_RESULT, TRANSFER),
            new RuleViolation(Rule.ENTRY_WITHOUT_ONE_RESULT, BAD));
  }

  @Test
  void aTransferEntryWithExtraPostingsIsReported() throws SQLException {
    execute(
        owner,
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
        owner,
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
        owner,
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
        owner,
        "SET session_replication_role = replica",
        entry(BAD, "REVERSAL", REVERSAL),
        posting(BAD, ALICE, "DEBIT", 50),
        posting(BAD, BOB, "CREDIT", 50));

    assertThat(service.reconcile().ruleViolations())
        .containsExactly(new RuleViolation(Rule.REVERSAL_OF_REVERSAL, BAD));
  }

  @Test
  void aTransferCommittedDuringTheRunIsNotSeen() {
    AtomicInteger statements = new AtomicInteger();
    Runnable commitATransfer =
        () -> {
          try {
            // As the owner, because the runtime role cannot insert a key with its result in one go.
            execute(
                owner,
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

  private static DataSource dataSource(String database, String user, String password) {
    String url =
        "jdbc:postgresql://"
            + POSTGRES.getHost()
            + ":"
            + POSTGRES.getMappedPort(5432)
            + "/"
            + database;
    return new DriverManagerDataSource(url, user, password);
  }

  /** Runs the statements on one connection, in one transaction unless there is only one. */
  private static void execute(DataSource dataSource, String... sql) throws SQLException {
    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      // CREATE DATABASE is not allowed inside a transaction.
      connection.setAutoCommit(sql.length == 1);
      for (String each : sql) {
        statement.execute(each);
      }
      if (sql.length > 1) {
        connection.commit();
      }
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
    return ("INSERT INTO idempotency_keys"
            + " (caller_id, idempotency_key, operation, request_hash, result)"
            + " VALUES (uuidv7(), 'test', 'TEST', sha256('test'),"
            + " jsonb_build_object('entryId', '%s'))")
        .formatted(entry);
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
}
