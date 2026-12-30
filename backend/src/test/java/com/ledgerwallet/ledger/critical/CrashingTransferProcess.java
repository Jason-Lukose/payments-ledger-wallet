package com.ledgerwallet.ledger.critical;

import com.ledgerwallet.ledger.LedgerApplication;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.InterceptedDataSource;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * The process that {@link CrashRecoveryIT} kills. It boots the real application, performs one real
 * transfer, and stops at the chosen point so that the parent can send SIGKILL there. All of this is
 * done by wrapping the DataSource bean from outside: production code has no crash hook.
 *
 * <p>Arguments: point, caller id, idempotency key, from account, to account, amount in USD cents,
 * and the pause in microseconds between announcing {@link Point#AROUND_COMMIT} and committing. The
 * database URL and passwords come from the environment.
 */
public final class CrashingTransferProcess {

  static final String REACHED = "CRASH-POINT-REACHED ";

  // Longer than the parent ever waits. An orphaned child still ends by itself.
  private static final Duration LIFETIME = Duration.ofMinutes(2);

  /**
   * Where the transfer is stopped. {@code blockBefore} is the start of the first statement that
   * must not run: stopping just before it means everything ahead of it has run. {@code
   * lastOnServer} is what PostgreSQL must then report as the connection's latest statement, which
   * lets the parent check the position without taking this process's word for it.
   */
  enum Point {
    AFTER_IDEMPOTENCY_INSERT("SELECT b.account_id", "INSERT INTO idempotency_keys"),
    AFTER_ENTRY_INSERT("INSERT INTO postings", "INSERT INTO journal_entries"),
    AFTER_POSTINGS("UPDATE account_balances", "INSERT INTO postings"),
    AFTER_BALANCE_UPDATES("INSERT INTO transfers", "UPDATE account_balances"),
    BEFORE_COMMIT("COMMIT", "UPDATE idempotency_keys"),
    /** COMMIT is sent, and the parent keeps PostgreSQL busy inside it. */
    DURING_COMMIT(null, "COMMIT"),
    /** The kill races the COMMIT: this process pauses a random moment before sending it. */
    AROUND_COMMIT(null, null),
    /** commit() has returned, and the caller of the service has not received the result. */
    AFTER_COMMIT(null, "COMMIT");

    private final String blockBefore;
    final String lastOnServer;

    Point(String blockBefore, String lastOnServer) {
      this.blockBefore = blockBefore;
      this.lastOnServer = lastOnServer;
    }
  }

  private CrashingTransferProcess() {}

  public static void main(String[] args) {
    Point point = Point.valueOf(args[0]);
    TransferCommand command =
        new TransferCommand(
            UUID.fromString(args[1]),
            args[2],
            UUID.fromString(args[3]),
            UUID.fromString(args[4]),
            new Money(Long.parseLong(args[5]), "USD"));

    Duration pauseBeforeCommit = Duration.ofNanos(Long.parseLong(args[6]) * 1_000);

    AtomicBoolean armed = new AtomicBoolean();
    SpringApplication application = new SpringApplication(LedgerApplication.class);
    application.setWebApplicationType(WebApplicationType.NONE);
    application.addInitializers(context -> prepare(context, point, pauseBeforeCommit, armed));
    try (ConfigurableApplicationContext context = application.run()) {
      armed.set(true); // start-up statements and commits are not the ones under test
      context.getBean(TransferService.class).transfer(command);
    }
    // Reaching this line means the chosen point was never hit.
    System.exit(3);
  }

  private static void prepare(
      ConfigurableApplicationContext context,
      Point point,
      Duration pauseBeforeCommit,
      AtomicBoolean armed) {
    // The test classpath is on this process too: keep test classes out of the component scan.
    context.getBeanFactory().registerSingleton("excludeTestClasses", new ExcludeTestClasses());
    context
        .getBeanFactory()
        .addBeanPostProcessor(
            new BeanPostProcessor() {
              @Override
              public Object postProcessAfterInitialization(Object bean, String beanName) {
                return bean instanceof DataSource real
                    ? crashingAt(real, point, pauseBeforeCommit, armed)
                    : bean;
              }
            });
  }

  private static DataSource crashingAt(
      DataSource real, Point point, Duration pauseBeforeCommit, AtomicBoolean armed) {
    InterceptedDataSource beforeStatements =
        new InterceptedDataSource(
            real,
            sql -> {
              if (!armed.get()) {
                return;
              }
              if (point.blockBefore != null && sql.startsWith(point.blockBefore)) {
                announceAndBlock(point);
              }
              if (sql.equals("COMMIT")
                  && (point == Point.DURING_COMMIT || point == Point.AROUND_COMMIT)) {
                announce(point);
                Thread.sleep(pauseBeforeCommit); // zero for DURING_COMMIT
              }
            });
    return new DelegatingDataSource(beforeStatements) {
      @Override
      public Connection getConnection() throws SQLException {
        Connection connection = super.getConnection();
        InvocationHandler handler =
            (proxy, method, args) -> {
              Object result = call(connection, method, args);
              // Only the points defined by COMMIT stop here. For DURING_COMMIT and AROUND_COMMIT
              // this just stops the process from finishing normally before the parent's signal.
              if (armed.get() && point.blockBefore == null && method.getName().equals("commit")) {
                if (point == Point.AFTER_COMMIT) {
                  announce(point);
                }
                block();
              }
              return result;
            };
        return (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
      }
    };
  }

  private static Object call(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static void announceAndBlock(Point point) {
    announce(point);
    block();
  }

  private static void announce(Point point) {
    System.out.println(REACHED + point);
    System.out.flush();
  }

  /** Never returns: the process is killed here, or halts itself without any clean-up. */
  private static void block() {
    try {
      Thread.sleep(LIFETIME);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    Runtime.getRuntime().halt(4);
  }

  private static final class ExcludeTestClasses extends TypeExcludeFilter {

    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
      return reader.getResource().getURL().toString().contains("/test-classes/");
    }

    @Override
    public boolean equals(Object other) {
      return other != null && getClass() == other.getClass();
    }

    @Override
    public int hashCode() {
      return getClass().hashCode();
    }
  }
}
