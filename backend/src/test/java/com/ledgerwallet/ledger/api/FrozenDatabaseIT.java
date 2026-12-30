package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.DockerClient;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/**
 * The database stops answering without closing its connections, as when its machine hangs. Every
 * request must still get an answer, before the test's client gives up after 30 seconds.
 */
class FrozenDatabaseIT extends WalletTestBase {

  private static final DockerClient DOCKER = DockerClientFactory.lazyClient();

  @Test
  void everyRequestIsAnsweredAndARetryMovesTheMoneyOnce() throws Exception {
    User alice = newUser("Alice", 1_000);
    User bob = newUser("Bob");
    String key = newKey();
    HttpResponse<String> halfway;
    HttpResponse<String> late;
    HttpResponse<String> later;

    try (Connection lock = ownerConnection()) {
      lock.setAutoCommit(false);
      lockBalance(lock, alice);
      // Has done part of its work, and waits for the lock when the database freezes.
      CompletableFuture<HttpResponse<String>> transfer =
          CompletableFuture.supplyAsync(() -> post(alice, "/v1/transfers", key, payment(bob, 100)));
      awaitWaitingFor(lock);

      DOCKER.pauseContainerCmd(POSTGRES.getContainerId()).exec();
      try {
        late = timed("a new request", () -> get(bob, "/v1/accounts/" + bob.account()));
        halfway = timed("the transfer, after that", transfer::join);
        // By now the pool has found out that its connections are dead, and cannot open new ones.
        later = timed("a later request", () -> get(bob, "/v1/accounts/" + bob.account()));
      } finally {
        DOCKER.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
      }
    }

    for (HttpResponse<String> response : List.of(late, halfway, later)) {
      refused(response, 503, "SERVICE_UNAVAILABLE");
      assertThat(JsonPath.<String>read(response.body(), "$.detail"))
          .contains("may or may not have taken effect", "same idempotency key");
    }
    ok(post(alice, "/v1/transfers", key, payment(bob, 100)));
    ok(post(alice, "/v1/transfers", key, payment(bob, 100)));
    assertBalance(alice, 900, 0);
    assertBalance(bob, 100, 0);
  }

  private static HttpResponse<String> timed(String what, Supplier<HttpResponse<String>> request) {
    long start = System.nanoTime();
    HttpResponse<String> response = request.get();
    long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
    System.out.printf("Frozen database: %s was answered after %d ms%n", what, millis);
    return response;
  }

  private static void lockBalance(Connection connection, User user) throws SQLException {
    try (var lock =
        connection.prepareStatement(
            "SELECT 1 FROM account_balances WHERE account_id = ? FOR UPDATE")) {
      lock.setObject(1, user.account());
      lock.execute();
    }
  }

  /** Until PostgreSQL reports that another connection waits for this one. */
  private static void awaitWaitingFor(Connection holder) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
    try (var query =
        holder.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity"
                + " WHERE pg_backend_pid() = ANY (pg_blocking_pids(pid))")) {
      while (System.nanoTime() < deadline) {
        try (var row = query.executeQuery()) {
          row.next();
          if (row.getInt(1) > 0) {
            return;
          }
        }
        Thread.sleep(5); // only paces the polling; the database state is what is waited for
      }
    }
    throw new AssertionError("the transfer never waited for the lock");
  }
}
