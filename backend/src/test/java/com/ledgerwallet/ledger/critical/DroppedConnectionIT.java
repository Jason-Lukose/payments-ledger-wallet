package com.ledgerwallet.ledger.critical;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.critical.ConcurrentRunner.RowLock;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Critical test 16 over a real connection: the client sends a request, hangs up without reading the
 * answer, and sends it again with the same key. {@link LostResponseIT} loses the answer between
 * PostgreSQL and the application; here it is lost between the application and the client.
 *
 * <p>Where the drop happens is never left to timing. The test holds Alice's balance row, which
 * every operation here needs, and PostgreSQL reports when the request is waiting for it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DroppedConnectionIT extends OwnDatabaseTestBase {

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @DynamicPropertySource
  static void issuer(DynamicPropertyRegistry registry) {
    registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", TestIssuer::uri);
  }

  @LocalServerPort int port;
  @Autowired JdbcClient jdbc;
  @Autowired ReconciliationService reconciliation;

  private User alice;
  private User bob;

  record User(UUID id, String username, UUID account, String token) {}

  record Request(User sender, String path, String key, String body) {}

  /** Each prepares a request that moves 100 cents between Alice and Bob. */
  enum Operation {
    TRANSFER(-100) {
      @Override
      Request prepare(DroppedConnectionIT test) {
        return request(test.alice, "/v1/transfers", test.payment());
      }
    },
    CAPTURE(-100) {
      @Override
      Request prepare(DroppedConnectionIT test) {
        String hold = test.ok(request(test.alice, "/v1/holds", test.payment()), "holdId");
        return request(test.bob, "/v1/holds/" + hold + "/capture", AMOUNT);
      }
    },
    REFUND(100) {
      @Override
      Request prepare(DroppedConnectionIT test) {
        String transfer =
            test.ok(request(test.alice, "/v1/transfers", test.payment()), "transferId");
        return request(test.bob, "/v1/transfers/" + transfer + "/refunds", AMOUNT);
      }
    };

    /** How much Alice's balance changes. Bob's changes by the opposite. */
    final long aliceChange;

    Operation(long aliceChange) {
      this.aliceChange = aliceChange;
    }

    abstract Request prepare(DroppedConnectionIT test);
  }

  private static final String AMOUNT = "{\"amountMinor\": 100, \"currency\": \"USD\"}";

  @BeforeEach
  void people() {
    alice = newUser("alice");
    bob = newUser("bob");
  }

  @AfterEach
  void theLedgerReconciles() {
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    assertThat(report.entriesChecked()).isPositive();
  }

  /** The client is gone before the request can have got past the lock, or even been read. */
  @ParameterizedTest
  @EnumSource
  void droppedStraightAfterSending(Operation operation) throws Exception {
    Request request = operation.prepare(this);
    State before = state();

    try (RowLock lock = lockAlice()) {
      send(request).close();
      lock.awaitBlocked(1); // the server works on it all the same
      assertThat(state()).isEqualTo(before);
    }

    assertRetriesGetTheStoredResult(operation, request, before);
  }

  @ParameterizedTest
  @EnumSource
  void droppedInsideTheTransaction(Operation operation) throws Exception {
    Request request = operation.prepare(this);
    State before = state();

    try (RowLock lock = lockAlice();
        Socket client = send(request)) {
      lock.awaitBlocked(1); // the key is inserted, and no money has moved
      client.close();
      assertThat(state()).isEqualTo(before);
    }

    assertRetriesGetTheStoredResult(operation, request, before);
  }

  @ParameterizedTest
  @EnumSource
  void droppedAfterTheCommitWithoutReadingTheAnswer(Operation operation) throws Exception {
    Request request = operation.prepare(this);
    State before = state();

    try (Socket client = send(request)) {
      awaitStoredResult(request); // another connection sees it, so it is committed
      assertThat(client.isClosed()).isFalse();
    }

    assertRetriesGetTheStoredResult(operation, request, before);
  }

  /** Both retries arrive while the dropped request is still inside its transaction. */
  @ParameterizedTest
  @EnumSource
  void twoRetriesAtOnceWhileTheDroppedRequestIsStillRunning(Operation operation) throws Exception {
    Request request = operation.prepare(this);
    State before = state();
    Callable<HttpResponse<String>> retry = () -> exchange(request);

    HttpResponse<String> first;
    HttpResponse<String> second;
    try (ExecutorService threads = Executors.newFixedThreadPool(2);
        RowLock lock = lockAlice()) {
      try (Socket client = send(request)) {
        lock.awaitBlocked(1);
      }
      Future<HttpResponse<String>> one = threads.submit(retry);
      Future<HttpResponse<String>> two = threads.submit(retry);
      lock.awaitBlocked(3); // the dropped one on the balance, the retries on its key
      lock.release();
      first = one.get();
      second = two.get();
    }

    HttpResponse<String> later = assertRetriesGetTheStoredResult(operation, request, before);
    for (HttpResponse<String> answer : List.of(first, second)) {
      assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
      assertThat(answer.body()).isEqualTo(later.body());
    }
  }

  /**
   * The client only stops sending, and still reads. The server cannot tell that from hanging up,
   * and its answer proves that it has finished with the request before the test looks.
   */
  @ParameterizedTest
  @EnumSource
  void cutOffHalfwayThroughTheBody(Operation operation) throws Exception {
    Request request = operation.prepare(this);
    State before = state();

    try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port)) {
      byte[] whole = bytes(request);
      client.getOutputStream().write(whole, 0, whole.length - request.body().length() / 2);
      client.shutdownOutput();
      assertThat(new String(client.getInputStream().readAllBytes(), UTF_8))
          .startsWith(
              "HTTP/1.1 400 ") // not a 500, which would log an error for each bad connection
          .contains("MALFORMED_REQUEST");
    }

    assertThat(state()).isEqualTo(before);
    assertThat(storedResult(request)).isEmpty();
    exchange(request); // the key is still free
    assertRetriesGetTheStoredResult(operation, request, before);
  }

  // --- Checks ---

  /** What can be seen from outside: both balances, and every journal entry. */
  record State(long alice, long bob, List<UUID> entries) {}

  private State state() {
    return new State(
        balance(alice),
        balance(bob),
        jdbc.sql("SELECT id FROM journal_entries ORDER BY id").query(UUID.class).list());
  }

  /** Compares with what was stored before the first retry, and returns the retry's answer. */
  private HttpResponse<String> assertRetriesGetTheStoredResult(
      Operation operation, Request request, State before) throws InterruptedException {
    String stored = awaitStoredResult(request);

    HttpResponse<String> retry = exchange(request);
    assertThat(retry.statusCode()).as(retry.body()).isEqualTo(200);
    assertThat(exchange(request).body()).isEqualTo(retry.body());

    Map<String, Object> answer = JsonPath.read(retry.body(), "$");
    Map<String, Object> result = JsonPath.read(stored, "$");
    if (operation == Operation.CAPTURE) {
      assertThat(request.path()).contains((String) answer.get("holdId"));
      assertThat(answer).containsEntry("capturedMinor", result.get("amountMinor"));
    } else {
      assertThat(answer)
          .containsEntry("transferId", result.get("transferId"))
          .containsEntry("amountMinor", result.get("amountMinor"));
    }
    assertThat(storedResult(request)).contains(stored);

    State after = state();
    assertThat(after.alice()).isEqualTo(before.alice() + operation.aliceChange);
    assertThat(after.bob()).isEqualTo(before.bob() - operation.aliceChange);
    assertThat(after.entries())
        .hasSize(before.entries().size() + 1)
        .containsAll(before.entries())
        .contains(UUID.fromString((String) result.get("entryId")));
    return retry;
  }

  private String awaitStoredResult(Request request) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      Optional<String> stored = storedResult(request);
      if (stored.isPresent()) {
        return stored.get();
      }
      Thread.sleep(2); // only paces the polling; the database state is what is waited for
    }
    throw new AssertionError("the request never committed");
  }

  private Optional<String> storedResult(Request request) {
    return jdbc.sql(
            """
            SELECT CAST(result AS text) FROM idempotency_keys
             WHERE caller_id = :caller AND idempotency_key = :key
            """)
        .param("caller", request.sender().id())
        .param("key", request.key())
        .query(String.class)
        .optional();
  }

  private long balance(User user) {
    return jdbc.sql("SELECT balance_minor FROM account_balances WHERE account_id = :id")
        .param("id", user.account())
        .query(Long.class)
        .single();
  }

  private RowLock lockAlice() throws Exception {
    return new RowLock(databaseUrl, OWNER_PASSWORD, alice.account());
  }

  // --- Requests ---

  private static Request request(User sender, String path, String body) {
    return new Request(sender, path, UUID.randomUUID().toString(), body);
  }

  private String payment() {
    return AMOUNT.replace("{", "{\"username\": \"" + bob.username() + "\", ");
  }

  private User newUser(String name) {
    UUID id = UUID.randomUUID();
    String username = name + "_" + id.toString().substring(0, 8);
    String token = TestIssuer.token(id, username, name);
    HttpResponse<String> me = exchange(builder("/v1/me", token));
    assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
    UUID account = UUID.fromString(JsonPath.read(me.body(), "$.accountId"));
    User user = new User(id, username, account, token);
    ok(request(user, "/v1/deposits", AMOUNT.replace("100", "500")), "amountMinor");
    return user;
  }

  /** Sends a request that must succeed, and returns one field of the answer. */
  private String ok(Request request, String field) {
    HttpResponse<String> response = exchange(request);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JsonPath.read(response.body(), "$." + field).toString();
  }

  private HttpResponse<String> exchange(Request request) {
    return exchange(
        builder(request.path(), request.sender().token())
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", request.key())
            .POST(BodyPublishers.ofString(request.body())));
  }

  private HttpRequest.Builder builder(String path, String token) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer " + token);
  }

  private static HttpResponse<String> exchange(HttpRequest.Builder request) {
    try {
      return HTTP.send(request.build(), BodyHandlers.ofString());
    } catch (IOException e) {
      throw new AssertionError("no answer", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }

  /** Sends the whole request and leaves the connection open, with nothing read from it. */
  private Socket send(Request request) throws IOException {
    Socket client = new Socket(InetAddress.getLoopbackAddress(), port);
    client.getOutputStream().write(bytes(request));
    return client;
  }

  private static byte[] bytes(Request request) {
    return """
    POST %s HTTP/1.1\r
    Host: test\r
    Connection: close\r
    Authorization: Bearer %s\r
    Content-Type: application/json\r
    Content-Length: %d\r
    Idempotency-Key: %s\r
    \r
    %s\
    """
        .formatted(
            request.path(),
            request.sender().token(),
            request.body().length(),
            request.key(),
            request.body())
        .getBytes(UTF_8);
  }
}
