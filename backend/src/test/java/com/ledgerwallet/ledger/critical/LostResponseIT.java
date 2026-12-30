package com.ledgerwallet.ledger.critical;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.LedgerApplication;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Critical test 16: the transfer commits, but the caller gets a connection failure instead of the
 * result, and sends the same request again.
 */
class LostResponseIT extends OwnDatabaseTestBase {

  /** Set to make the next commit succeed in PostgreSQL and then fail in the application. */
  private static final AtomicBoolean LOSE_NEXT_RESPONSE = new AtomicBoolean();

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  private final UUID alice = UUID.randomUUID();

  @Test
  void aRetryAfterALostResponseReturnsTheOriginalTransfer() throws Exception {
    long entriesBefore = reconciliation.reconcile().entriesChecked();
    UUID from = funded(500);
    UUID to = accounts.openAccount(UUID.randomUUID(), "USD");
    TransferCommand command = new TransferCommand(alice, key(), from, to, usd(100));

    loseTheResponse(command);
    Completed recorded = recordedTransfer(from, to, usd(100)); // it did commit

    assertThat(transfers.transfer(command)).isEqualTo(recorded);
    assertMovedOnce(command, recorded);
    assertReconciled(entriesBefore + 2);
  }

  @Test
  void aRestartedApplicationAnswersTheRetryWithTheOriginalTransfer() throws Exception {
    long entriesBefore = reconciliation.reconcile().entriesChecked();
    UUID from = funded(500);
    UUID to = accounts.openAccount(UUID.randomUUID(), "USD");
    TransferCommand command = new TransferCommand(alice, key(), from, to, usd(100));

    loseTheResponse(command);
    Completed recorded = recordedTransfer(from, to, usd(100));

    // A second application: new pool, new services, nothing in memory from the first.
    try (ConfigurableApplicationContext restarted =
        new SpringApplicationBuilder(LedgerApplication.class)
            .web(WebApplicationType.NONE)
            .run(
                "--spring.datasource.url=" + databaseUrl,
                "--spring.datasource.password=" + APP_PASSWORD,
                "--spring.flyway.password=" + OWNER_PASSWORD)) {
      TransferService after = restarted.getBean(TransferService.class);
      assertThat(after).isNotSameAs(transfers);
      assertThat(after.transfer(command)).isEqualTo(recorded);
    }
    assertMovedOnce(command, recorded);
    assertReconciled(entriesBefore + 2);
  }

  @Test
  void aLostRefusalIsStillTheAnswerAfterTheMoneyArrives() {
    long entriesBefore = reconciliation.reconcile().entriesChecked();
    UUID from = funded(50);
    UUID to = accounts.openAccount(UUID.randomUUID(), "USD");
    TransferCommand command = new TransferCommand(alice, key(), from, to, usd(100));

    loseTheResponse(command);
    deposit(from, 1_000);

    assertThat(transfers.transfer(command)).isEqualTo(new Rejected(Code.INSUFFICIENT_FUNDS));
    assertThat(balance(from)).isEqualTo(1_050);
    assertThat(balance(to)).isZero();
    assertReconciled(entriesBefore + 2); // the two deposits only
  }

  private void loseTheResponse(TransferCommand command) {
    LOSE_NEXT_RESPONSE.set(true);
    assertThatThrownBy(() -> transfers.transfer(command))
        .hasStackTraceContaining("connection lost after commit");
    assertThat(LOSE_NEXT_RESPONSE).isFalse();
  }

  /** What the database says happened, read before the retry. Exactly one transfer must exist. */
  private Completed recordedTransfer(UUID from, UUID to, Money amount) {
    return jdbc.sql("SELECT id, entry_id FROM transfers WHERE from_account_id = :from")
        .param("from", from)
        .query((row, n) ->
            new Completed(
                row.getObject("entry_id", UUID.class),
                row.getObject("id", UUID.class),
                from,
                to,
                amount))
        .single();
  }

  private void assertMovedOnce(TransferCommand command, Completed recorded) {
    assertThat(recordedTransfer(recorded.fromAccountId(), recorded.toAccountId(), command.amount()))
        .isEqualTo(recorded);
    assertThat(balance(command.fromAccountId())).isEqualTo(400);
    assertThat(balance(command.toAccountId())).isEqualTo(100);
  }

  private void assertReconciled(long entries) {
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.entriesChecked()).isEqualTo(entries);
  }

  private UUID funded(long cents) {
    UUID account = accounts.openAccount(alice, "USD");
    deposit(account, cents);
    return account;
  }

  private void deposit(UUID account, long cents) {
    MoneyResult result = transfers.deposit(new DepositCommand(alice, key(), account, usd(cents)));
    assertThat(result).isInstanceOf(Completed.class);
  }

  private long balance(UUID account) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", account)
        .query(Long.class)
        .single();
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  /** Puts the failing connection under the application's own services. */
  @TestConfiguration(proxyBeanMethods = false)
  static class LoseResponses {

    @Bean
    static BeanPostProcessor responseLosingDataSource() {
      return new BeanPostProcessor() {
        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
          if (!(bean instanceof DataSource dataSource)) {
            return bean;
          }
          return new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
              return losingAfterCommit(super.getConnection());
            }
          };
        }
      };
    }

    private static Connection losingAfterCommit(Connection real) {
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                Object result;
                try {
                  result = method.invoke(real, args);
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
                // Only after the real COMMIT has returned: PostgreSQL has made it durable.
                if (method.getName().equals("commit") && LOSE_NEXT_RESPONSE.getAndSet(false)) {
                  throw new SQLException("connection lost after commit", "08006");
                }
                return result;
              });
    }
  }
}
