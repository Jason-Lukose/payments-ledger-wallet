package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.support.PostgresTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Shared helpers. The database is shared, so every test works with accounts it opened itself. */
abstract class ServiceTestBase extends PostgresTestBase {

  @Autowired AccountService accountService;
  @Autowired TransferService transferService;
  @Autowired JdbcClient jdbc;
  @Autowired DataSource dataSource;

  static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  UUID openAccount(UUID owner) {
    return accountService.openAccount(owner, "USD");
  }

  UUID openFunded(UUID owner, long cents) {
    UUID account = openAccount(owner);
    transferService.deposit(new DepositCommand(owner, account, usd(cents)));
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
