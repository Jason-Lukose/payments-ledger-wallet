package com.ledgerwallet.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConflictRetryIT extends ServiceTestBase {

  private final UUID alice = UUID.randomUUID();
  private UUID from;
  private UUID to;
  // The two accounts in the order the application locks them.
  private UUID lockedFirst;
  private UUID lockedSecond;

  @BeforeEach
  void openAccounts() {
    from = openFunded(alice, 500);
    to = openAccount(UUID.randomUUID());
    List<UUID> ordered =
        jdbc.sql("SELECT id FROM accounts WHERE id IN (:ids) ORDER BY id")
            .param("ids", List.of(from, to))
            .query(UUID.class)
            .list();
    lockedFirst = ordered.get(0);
    lockedSecond = ordered.get(1);
  }

  @Test
  void aRealDeadlockIsRetriedAndMovesTheMoneyOnce() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    TransferService service = serviceOver(sql -> countAttempt(sql, attempts));

    MoneyResult result = transferAgainstDeadlock(service).get();

    assertThat(result).isInstanceOf(Completed.class);
    assertThat(attempts).hasValue(2);
    assertThat(transfersFrom(from)).isEqualTo(1);
    assertThat(balanceOf(from)).isEqualTo(400);
    assertThat(balanceOf(to)).isEqualTo(100);
  }

  @Test
  void aRealDeadlockIsRethrownWhenNoAttemptsAreLeft() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    TransferService service =
        serviceOver(sql -> countAttempt(sql, attempts), settings(1, Duration.ofSeconds(5)));

    Future<MoneyResult> result = transferAgainstDeadlock(service);

    assertThatThrownBy(result::get)
        .isInstanceOf(ExecutionException.class)
        .hasStackTraceContaining("deadlock detected");
    assertThat(attempts).hasValue(1);
    assertThat(transfersFrom(from)).isZero();
    assertThat(balanceOf(from)).isEqualTo(500);
  }

  @ParameterizedTest
  @ValueSource(strings = {"40P01", "40001"})
  void attemptsStopAtTheLimit(String conflict) {
    AtomicInteger attempts = new AtomicInteger();
    TransferService service =
        serviceOver(
            sql -> {
              countAttempt(sql, attempts);
              if (sql.startsWith("INSERT INTO transfers")) {
                throw new SQLException("injected conflict", conflict);
              }
            },
            settings(3, Duration.ofSeconds(5)));

    assertThatThrownBy(() -> service.transfer(command()))
        .hasStackTraceContaining("injected conflict");

    assertThat(attempts).hasValue(3);
    assertThat(balanceOf(from)).isEqualTo(500);
    assertThat(transfersFrom(from)).isZero();
  }

  @Test
  void aConflictReportedAtCommitIsRetriedToo() {
    AtomicInteger attempts = new AtomicInteger();
    TransferService service =
        serviceOver(sql -> {
          countAttempt(sql, attempts);
          if (sql.equals("COMMIT") && attempts.get() == 1) {
            throw new SQLException("injected conflict", "40001");
          }
        });

    assertThat(service.transfer(command())).isInstanceOf(Completed.class);
    assertThat(attempts).hasValue(2);
    assertThat(transfersFrom(from)).isEqualTo(1);
  }

  @Test
  void aLostConnectionIsNotRetried() {
    AtomicInteger attempts = new AtomicInteger();
    TransferService service =
        serviceOver(sql -> {
          countAttempt(sql, attempts);
          if (sql.equals("COMMIT")) {
            throw new SQLException("injected connection loss", "08006");
          }
        });

    assertThatThrownBy(() -> service.transfer(command()))
        .hasStackTraceContaining("injected connection loss");

    assertThat(attempts).hasValue(1);
  }

  @Test
  void aLockedBalanceTimesOutAsInProgressAndStoresNothing() throws SQLException {
    TransferCommand command = command();
    TransferService impatient = serviceOver(sql -> {}, settings(5, Duration.ofMillis(200)));

    try (Connection outside = ownerConnection()) {
      outside.setAutoCommit(false);
      lock(outside, from);

      assertThatThrownBy(() -> impatient.transfer(command))
          .isInstanceOf(RequestInProgressException.class);
      outside.rollback();
    }

    assertThat(transfersFrom(from)).isZero();
    assertThat(impatient.transfer(command)).isInstanceOf(Completed.class);
  }

  @Test
  void aDuplicateOfAnUnfinishedRequestTimesOutAsInProgress() throws SQLException {
    TransferCommand command = command();
    TransferService impatient = serviceOver(sql -> {}, settings(5, Duration.ofMillis(200)));

    try (Connection outside = ownerConnection();
        PreparedStatement unfinished =
            outside.prepareStatement(
                "INSERT INTO idempotency_keys"
                    + " (caller_id, idempotency_key, operation, request_hash)"
                    + " VALUES (?, ?, 'TRANSFER', sha256('other'))")) {
      outside.setAutoCommit(false);
      unfinished.setObject(1, alice);
      unfinished.setString(2, command.idempotencyKey());
      unfinished.executeUpdate();

      assertThatThrownBy(() -> impatient.transfer(command))
          .isInstanceOf(RequestInProgressException.class);
      outside.rollback();
    }

    assertThat(impatient.transfer(command)).isInstanceOf(Completed.class);
  }

  /**
   * Makes the service's first attempt deadlock with an outside connection. The outside one holds
   * the second balance, the service takes the first and waits for the second, then the outside one
   * asks for the first. Returns the finished (successful or failed) transfer.
   */
  private Future<MoneyResult> transferAgainstDeadlock(TransferService service) throws Exception {
    try (ExecutorService thread = Executors.newSingleThreadExecutor();
        Connection outside = superuserConnection(); // may set deadlock_timeout
        Statement settings = outside.createStatement()) {
      outside.setAutoCommit(false);
      // PostgreSQL aborts whichever waiter checks for a deadlock first. The service checks after
      // the
      // default 1s; this makes sure the outside connection is never the one to notice.
      settings.execute("SET LOCAL deadlock_timeout = '30s'");
      settings.execute("SET LOCAL lock_timeout = '10s'");
      lock(outside, lockedSecond);

      Future<MoneyResult> result = thread.submit(() -> service.transfer(command()));
      awaitBlocked("FOR UPDATE OF b");
      lock(outside, lockedFirst); // returns once PostgreSQL has aborted the service's transaction
      outside.rollback(); // lets the retry through
      return result;
    } // closing the executor waits for the transfer to finish
  }

  private TransferCommand command() {
    return new TransferCommand(alice, newKey(), from, to, usd(100));
  }

  private static void lock(Connection connection, UUID account) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE")) {
      statement.setObject(1, account);
      statement.execute();
    }
  }

  private static void countAttempt(String sql, AtomicInteger attempts) {
    if (sql.startsWith("INSERT INTO idempotency_keys")) {
      attempts.incrementAndGet();
    }
  }

  private static LedgerProperties settings(int maxAttempts, Duration lockTimeout) {
    return new LedgerProperties(
        lockTimeout,
        Duration.ofSeconds(30),
        new LedgerProperties.Retry(maxAttempts, Duration.ofMillis(1), Duration.ofMillis(5)));
  }
}
