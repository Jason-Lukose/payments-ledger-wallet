package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;

/** Shared helpers. The database is shared, so every test works with accounts it opened itself. */
abstract class ServiceTestBase extends PostgresTestBase {

  @Autowired AccountService accountService;
  @Autowired TransferService transferService;
  @Autowired JdbcClient jdbc;
  @Autowired DataSource dataSource;
  @Autowired LedgerProperties properties;
  @Autowired PaymentProperties payments;

  static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  static String newKey() {
    return UUID.randomUUID().toString();
  }

  /** The service wired over a connection the test can watch or break. */
  TransferService serviceOver(InterceptedDataSource.Hook hook) {
    return serviceOver(hook, properties);
  }

  TransferService serviceOver(InterceptedDataSource.Hook hook, LedgerProperties settings) {
    Wiring over = wire(hook, settings);
    return new TransferService(over.client, over.ledger, over.executor, payments);
  }

  record Wiring(JdbcClient client, Ledger ledger, IdempotentExecutor executor) {}

  /** What every money service is built from, over a connection the test can watch or break. */
  Wiring wire(InterceptedDataSource.Hook hook, LedgerProperties settings) {
    DataSource intercepted = new InterceptedDataSource(dataSource, hook);
    JdbcClient client = JdbcClient.create(intercepted);
    return new Wiring(
        client,
        new Ledger(client),
        new IdempotentExecutor(client, new JdbcTransactionManager(intercepted), settings));
  }

  /** Waits until PostgreSQL reports a backend stuck behind another one while running this SQL. */
  static void awaitBlocked(String sqlFragment) throws SQLException, InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    // Other roles are not shown what a connection is running.
    try (Connection superuser = superuserConnection();
        PreparedStatement blocked =
            superuser.prepareStatement(
                "SELECT 1 FROM pg_stat_activity"
                    + " WHERE cardinality(pg_blocking_pids(pid)) > 0 AND position(? in query) > 0")) {
      blocked.setString(1, sqlFragment);
      while (System.nanoTime() < deadline) {
        try (ResultSet rows = blocked.executeQuery()) {
          if (rows.next()) {
            return;
          }
        }
        Thread.sleep(5); // only paces the polling; the database state is what is waited for
      }
    }
    throw new AssertionError("nothing blocked on " + sqlFragment);
  }

  UUID openAccount(UUID owner) {
    return accountService.openAccount(owner, "USD");
  }

  UUID openFunded(UUID owner, long cents) {
    UUID account = openAccount(owner);
    transferService.deposit(new DepositCommand(owner, newKey(), account, usd(cents)));
    return account;
  }

  long balanceOf(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  long postingsOn(UUID account) {
    return jdbc.sql("SELECT count(*) FROM postings WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  long transfersFrom(UUID account) {
    return jdbc.sql("SELECT count(*) FROM transfers WHERE from_account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  /** A connection outside the application, as the schema owner. */
  static Connection ownerConnection() throws SQLException {
    return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ledger_owner", OWNER_PASSWORD);
  }
}
