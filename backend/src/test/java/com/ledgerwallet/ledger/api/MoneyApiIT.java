package com.ledgerwallet.ledger.api;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.service.HoldService;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The endpoints that move or reserve money, over real HTTP. Alice starts with 500 cents and Bob
 * with none.
 */
class MoneyApiIT extends WalletTestBase {

  private static final int HOLD_DAYS = 7;

  @Autowired HoldService holds;

  private final String operator = TestIssuer.operatorToken();
  private User alice;
  private User bob;

  @BeforeEach
  void people() {
    alice = newUser("Alice", 500);
    bob = newUser("Bob");
  }

  /** One request, ready to be sent any number of times. */
  record Call(String token, String path, String body) {}

  /**
   * Every POST endpoint. Each prepares whatever it needs, and returns a request that succeeds once;
   * {@code cents} is the amount in it, where it has one.
   */
  enum Endpoint {
    DEPOSIT(true) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        return new Call(test.alice.token(), "/v1/deposits", amount(cents));
      }
    },
    TRANSFER(true) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        return new Call(test.alice.token(), "/v1/transfers", payment(test.bob, cents));
      }
    },
    REFUND(true) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        String path = "/v1/transfers/" + test.transfer(100) + "/refunds";
        return new Call(test.bob.token(), path, amount(cents));
      }
    },
    HOLD(true) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        return new Call(test.alice.token(), "/v1/holds", payment(test.bob, cents));
      }
    },
    CAPTURE(true) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        return new Call(
            test.bob.token(), "/v1/holds/" + test.hold(100) + "/capture", amount(cents));
      }
    },
    RELEASE(false) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        return new Call(test.bob.token(), "/v1/holds/" + test.hold(100) + "/release", null);
      }
    },
    REVERSAL(false) {
      @Override
      Call prepare(MoneyApiIT test, long cents) {
        test.transfer(100);
        String path = "/v1/entries/" + test.latestEntry(test.alice) + "/reversal";
        return new Call(test.operator, path, null);
      }
    };

    final boolean hasBody;

    Endpoint(boolean hasBody) {
      this.hasBody = hasBody;
    }

    abstract Call prepare(MoneyApiIT test, long cents);
  }

  // --- What each endpoint does and returns ---

  @Test
  void aDeposit() {
    assertThat(ok(post(alice, "/v1/deposits", newKey(), amount(25))))
        .isEqualTo(Map.of("amountMinor", 25, "currency", "USD"));
    assertBalance(alice, 525, 0);
  }

  @Test
  void aTransferThatBothSidesCanRead() {
    Map<String, Object> sent = ok(post(alice, "/v1/transfers", newKey(), payment(bob, 120)));

    String id = (String) sent.get("transferId");
    assertThat(sent)
        .isEqualTo(
            Map.of(
                "transferId",
                id,
                "counterparty",
                bob.person(),
                "amountMinor",
                120,
                "feeMinor",
                0,
                "currency",
                "USD"));
    assertBalance(alice, 380, 0);
    assertBalance(bob, 120, 0);

    Map<String, Object> forSender = ok(get(alice, "/v1/transfers/" + id));
    assertThat(forSender)
        .containsOnlyKeys(
            "transferId",
            "direction",
            "counterparty",
            "amountMinor",
            "feeMinor",
            "refundedMinor",
            "reversed",
            "currency",
            "createdAt",
            "history")
        .containsEntry("transferId", id)
        .containsEntry("direction", "SENT")
        .containsEntry("counterparty", bob.person())
        .containsEntry("amountMinor", 120)
        .containsEntry("refundedMinor", 0)
        .containsEntry("reversed", false);
    assertThat(Instant.parse((String) forSender.get("createdAt")))
        .isBetween(Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
    assertThat(ok(get(bob, "/v1/transfers/" + id)))
        .containsEntry("direction", "RECEIVED")
        .containsEntry("counterparty", alice.person())
        .doesNotContainKey("feeMinor");
  }

  @Test
  void aPartialRefund() {
    UUID transfer = transfer(100);

    assertThat(ok(post(bob, "/v1/transfers/" + transfer + "/refunds", newKey(), amount(30))))
        .isEqualTo(
            Map.of(
                "transferId",
                transfer.toString(),
                "counterparty",
                alice.person(),
                "amountMinor",
                30,
                "currency",
                "USD"));
    assertBalance(alice, 430, 0);
    assertBalance(bob, 70, 0);
    assertThat(ok(get(alice, "/v1/transfers/" + transfer))).containsEntry("refundedMinor", 30);
  }

  @Test
  void aHoldThatIsPartlyCaptured() {
    Map<String, Object> created = ok(post(alice, "/v1/holds", newKey(), payment(bob, 200)));

    assertThat(created)
        .containsOnlyKeys(
            "holdId", "status", "counterparty", "amountMinor", "currency", "expiresAt")
        .containsEntry("status", "ACTIVE")
        .containsEntry("counterparty", bob.person())
        .containsEntry("amountMinor", 200);
    Instant expiresAt = Instant.parse((String) created.get("expiresAt"));
    assertThat(Duration.between(Instant.now(), expiresAt))
        .isBetween(Duration.ofDays(HOLD_DAYS).minusMinutes(1), Duration.ofDays(HOLD_DAYS));
    assertBalance(alice, 500, 200);

    String path = "/v1/holds/" + created.get("holdId");
    assertThat(ok(get(alice, path)))
        .containsOnlyKeys(
            "holdId",
            "role",
            "status",
            "counterparty",
            "amountMinor",
            "currency",
            "createdAt",
            "expiresAt",
            "history")
        .containsEntry("role", "PAYER")
        .containsEntry("status", "ACTIVE")
        .containsEntry("counterparty", bob.person())
        .containsEntry("expiresAt", created.get("expiresAt"));
    assertThat(ok(get(bob, path)))
        .containsEntry("role", "PAYEE")
        .containsEntry("counterparty", alice.person());

    assertThat(ok(post(bob, path + "/capture", newKey(), amount(150))))
        .isEqualTo(
            Map.of(
                "holdId",
                created.get("holdId"),
                "status",
                "CAPTURED",
                "counterparty",
                alice.person(),
                "capturedMinor",
                150,
                "currency",
                "USD"));
    assertBalance(alice, 350, 0);
    assertBalance(bob, 150, 0);
    assertThat(ok(get(alice, path)))
        .containsEntry("status", "CAPTURED")
        .containsEntry("amountMinor", 200)
        .containsEntry("capturedMinor", 150);
  }

  @Test
  void aReleasedHold() {
    UUID hold = hold(200);

    assertThat(ok(post(bob, "/v1/holds/" + hold + "/release", newKey(), null)))
        .containsOnlyKeys(
            "holdId", "status", "counterparty", "amountMinor", "currency", "expiresAt")
        .containsEntry("holdId", hold.toString())
        .containsEntry("status", "RELEASED")
        .containsEntry("counterparty", alice.person())
        .containsEntry("amountMinor", 200);
    assertBalance(alice, 500, 0);
    assertThat(ok(get(alice, "/v1/holds/" + hold))).containsEntry("status", "RELEASED");
  }

  @Test
  void aReversalByAnOperatorWhoWasToldTheEntry() {
    UUID transfer = transfer(100);
    String entry = latestEntry(alice);
    assertThat(latestEntry(bob)).isEqualTo(entry);

    Map<String, Object> reversal = ok(send(reversal(operator, entry)));

    assertThat(reversal)
        .containsOnlyKeys("entryId", "reversedEntryId", "amountMinor", "currency")
        .containsEntry("reversedEntryId", entry)
        .containsEntry("amountMinor", 100)
        .containsEntry("entryId", latestEntry(alice));
    assertBalance(alice, 500, 0);
    assertBalance(bob, 0, 0);
    assertThat(ok(get(bob, "/v1/transfers/" + transfer))).containsEntry("reversed", true);
  }

  @Test
  void anOperatorCannotTakeBackTheirOwnPayment() {
    User olivia = newOperator();
    ok(post(olivia, "/v1/deposits", newKey(), amount(100)));
    ok(post(olivia, "/v1/transfers", newKey(), payment(bob, 90)));
    String path = "/v1/entries/" + latestEntry(olivia) + "/reversal";

    refused(post(olivia, path, newKey(), null), 422, "OWN_ENTRY_REVERSAL");

    assertBalance(olivia, 10, 0);
    assertBalance(bob, 90, 0);
  }

  @Test
  void theEleventhActiveHoldForOnePersonIsRefused() {
    for (int i = 0; i < 10; i++) {
      hold(1);
    }

    refused(post(alice, "/v1/holds", newKey(), payment(bob, 1)), 422, "TOO_MANY_HOLDS");
    assertBalance(alice, 500, 10);
  }

  @Test
  void onlyAnOperatorCanReverse() {
    transfer(100);

    for (User user : List.of(alice, bob)) {
      refused(
          post(user, "/v1/entries/" + latestEntry(user) + "/reversal", newKey(), null),
          403,
          "FORBIDDEN");
    }
    assertBalance(alice, 400, 0);
  }

  // --- What happened to a transfer or a hold ---

  /** Each time is compared with the row that the event left in the ledger. */
  @Test
  void theHistoryOfATransferThatIsRefundedInParts() {
    String path = "/v1/transfers/" + transfer(100);
    Instant sent = entryTime();
    assertHistory(path, event("SENT", 100, sent));

    ok(post(bob, path + "/refunds", newKey(), amount(30)));
    Instant first = entryTime();
    ok(post(bob, path + "/refunds", newKey(), amount(30)));
    Instant second = entryTime();
    ok(post(bob, path + "/refunds", newKey(), amount(5)));

    assertHistory(
        path,
        event("SENT", 100, sent),
        event("REFUNDED", 30, first),
        event("REFUNDED", 30, second),
        event("REFUNDED", 5, entryTime()));
    assertThat(ok(get(alice, path))).containsEntry("refundedMinor", 65);
  }

  @Test
  void theHistoryOfAReversedTransfer() {
    String path = "/v1/transfers/" + transfer(100);
    Instant sent = entryTime();
    ok(send(reversal(operator, latestEntry(alice))));

    assertHistory(path, event("SENT", 100, sent), event("REVERSED", 100, entryTime()));
  }

  @Test
  void theHistoryOfAHoldThatIsCapturedAndThenReversed() {
    UUID hold = hold(200);
    String path = "/v1/holds/" + hold;
    Map<String, Object> created = event("CREATED", 200, holdTime(hold, "created_at"));
    assertHistory(path, created);

    ok(post(bob, path + "/capture", newKey(), amount(150)));
    Map<String, Object> captured = event("CAPTURED", 150, entryTime());
    assertHistory(path, created, captured);

    ok(send(reversal(operator, latestEntry(alice))));
    assertHistory(path, created, captured, event("REVERSED", 150, entryTime()));
  }

  @Test
  void theHistoryOfAReleasedHold() {
    UUID hold = hold(200);
    ok(post(bob, "/v1/holds/" + hold + "/release", newKey(), null));

    assertHistory(
        "/v1/holds/" + hold,
        event("CREATED", 200, holdTime(hold, "created_at")),
        event("RELEASED", 200, holdTime(hold, "finished_at")));
  }

  /** It expired at its deadline, whenever the job gets to it. */
  @Test
  void theHistoryOfAnExpiredHoldIsTheSameBeforeAndAfterTheJob() throws SQLException {
    UUID hold = overdueHold(alice, bob, 100);
    List<Map<String, Object>> expected =
        List.of(
            event("CREATED", 100, holdTime(hold, "created_at")),
            event("EXPIRED", 100, holdTime(hold, "expires_at")));
    assertThat(history(alice, "/v1/holds/" + hold)).isEqualTo(expected);

    holds.expireOverdue();

    assertThat(holdTime(hold, "finished_at")).isAfter(holdTime(hold, "expires_at"));
    assertThat(history(alice, "/v1/holds/" + hold)).isEqualTo(expected);
    assertThat(history(bob, "/v1/holds/" + hold)).isEqualTo(expected);
  }

  @SafeVarargs
  private void assertHistory(String path, Map<String, Object>... events) {
    for (User side : List.of(alice, bob)) {
      assertThat(history(side, path)).containsExactly(events);
    }
  }

  private List<Map<String, Object>> history(User user, String path) {
    return JsonPath.read(get(user, path).body(), "$.history");
  }

  private static Map<String, Object> event(String type, int amountMinor, Instant at) {
    return Map.of("type", type, "amountMinor", amountMinor, "createdAt", at.toString());
  }

  /** When Alice's newest entry was posted. */
  private Instant entryTime() {
    return jdbc.sql("SELECT created_at FROM journal_entries WHERE id = :entry")
        .param("entry", UUID.fromString(latestEntry(alice)))
        .query(OffsetDateTime.class)
        .single()
        .toInstant();
  }

  private Instant holdTime(UUID hold, String column) {
    return jdbc.sql("SELECT " + column + " FROM holds WHERE id = :hold")
        .param("hold", hold)
        .query(OffsetDateTime.class)
        .single()
        .toInstant();
  }

  // --- The idempotency key ---

  @ParameterizedTest
  @EnumSource
  void aReplayReturnsTheSameBytesAndMovesNothing(Endpoint endpoint) {
    Call call = endpoint.prepare(this, 40);
    String key = newKey();
    HttpResponse<String> first = send(call, key);
    ok(first);
    changeEverythingElse();
    List<Object> before = everything();

    assertSame(send(call, key), first);
    assertThat(everything()).isEqualTo(before);
  }

  /** The refusals here would all turn into successes if the request were run a second time. */
  static Stream<Arguments> refusalsThatWouldNowSucceed() {
    return Stream.of(
        arguments(Endpoint.TRANSFER, 501, "INSUFFICIENT_FUNDS"),
        arguments(Endpoint.HOLD, 501, "INSUFFICIENT_FUNDS"));
  }

  @ParameterizedTest
  @MethodSource("refusalsThatWouldNowSucceed")
  void aRefusalIsReplayedEvenWhenTheRequestWouldNowSucceed(
      Endpoint endpoint, long cents, String code) {
    Call call = endpoint.prepare(this, cents);
    String key = newKey();
    HttpResponse<String> first = send(call, key);
    refused(first, 422, code);

    ok(post(alice, "/v1/deposits", newKey(), amount(1_000)));

    assertSame(send(call, key), first);
    ok(send(call, newKey()));
  }

  @ParameterizedTest
  @EnumSource
  void everyRefusalIsReplayedWithTheSameBytes(Endpoint endpoint) {
    Call valid = endpoint.prepare(this, 40);
    Call refusedCall =
        endpoint.hasBody
            ? new Call(valid.token(), valid.path(), valid.body().replace("USD", "EUR"))
            : new Call(
                valid.token(),
                valid.path().replaceFirst("[0-9a-f-]{36}", UUID.randomUUID().toString()),
                null);
    String key = newKey();
    HttpResponse<String> first = send(refusedCall, key);
    refused(
        first,
        endpoint.hasBody ? 422 : 404,
        switch (endpoint) {
          case RELEASE -> "HOLD_NOT_FOUND";
          case REVERSAL -> "ENTRY_NOT_FOUND";
          default -> "CURRENCY_MISMATCH";
        });

    assertSame(send(refusedCall, key), first);
    refused(send(valid, key), 422, "IDEMPOTENCY_KEY_REUSED"); // so it really was stored
    ok(send(valid, newKey()));
  }

  @ParameterizedTest
  @EnumSource
  void aKeyUsedForADifferentRequestIsRefused(Endpoint endpoint) {
    Call original = endpoint.prepare(this, 40);
    Call different = endpoint.prepare(this, 41); // another amount, hold, transfer or entry
    String key = newKey();
    ok(send(original, key));
    List<Object> before = everything();

    refused(send(different, key), 422, "IDEMPOTENCY_KEY_REUSED");
    assertThat(everything()).isEqualTo(before);
  }

  @Test
  void aKeyUsedAtAnotherEndpointIsRefused() {
    String key = newKey();
    ok(post(alice, "/v1/transfers", key, payment(bob, 40)));

    refused(post(alice, "/v1/holds", key, payment(bob, 40)), 422, "IDEMPOTENCY_KEY_REUSED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/v1/transfers", "/v1/holds"})
  void theSameKeyWithOnlyAnotherRecipientMovesNothing(String path) {
    User carol = newUser("Carol");
    String key = newKey();
    HttpResponse<String> first = post(alice, path, key, payment(bob, 40));
    ok(first);
    List<Object> before = everything();

    refused(post(alice, path, key, payment(carol, 40)), 422, "IDEMPOTENCY_KEY_REUSED");
    // The name is looked up before the key, so here the unknown name is what gets reported.
    refused(
        post(alice, path, key, payment(bob, 40).replace("bob_", "nobody_")),
        404,
        "RECIPIENT_NOT_FOUND");
    assertThat(everything()).isEqualTo(before);
    assertSame(post(alice, path, key, payment(bob, 40)), first);
  }

  @Test
  void twoPeopleCanUseTheSameKey() {
    String key = newKey();
    ok(post(alice, "/v1/deposits", key, amount(1)));
    ok(post(bob, "/v1/deposits", key, amount(2)));

    assertBalance(bob, 2, 0);
  }

  static Stream<Named<List<String>>> unusableKeys() {
    return Stream.of(
        named("empty", List.of("")),
        named("spaces", List.of("   ")),
        named("256 characters", List.of("k".repeat(256))),
        named("a tab inside", List.of("a\tb")),
        named("sent twice", List.of("a", "b")),
        named("sent twice with the same value", List.of("a", "a")));
  }

  @ParameterizedTest
  @MethodSource("unusableKeys")
  void anUnusableKeyIsRefusedEverywhere(List<String> keys) {
    for (Endpoint endpoint : Endpoint.values()) {
      Call call = endpoint.prepare(this, 40);
      List<Object> before = everything();
      HttpRequest.Builder request = postRequest(call.token(), call.path(), call.body());
      keys.forEach(key -> request.header(KEY, key));

      refused(send(request), 400, "VALIDATION_FAILED");
      assertThat(everything()).as(endpoint.name()).isEqualTo(before);
    }
  }

  // Sent by hand, because Java's HTTP client replaces such characters with a question mark.
  @Test
  void aKeyThatIsNotAsciiIsRefused() throws IOException {
    String body = amount(40);
    String response;
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket
          .getOutputStream()
          .write(
              """
              POST /v1/deposits HTTP/1.1\r
              Host: test\r
              Connection: close\r
              Authorization: Bearer %s\r
              Content-Type: application/json\r
              Content-Length: %d\r
              Idempotency-Key: cl\u00e9\r
              \r
              %s\
              """
                  .formatted(alice.token(), body.length(), body)
                  .getBytes(UTF_8));
      response = new String(socket.getInputStream().readAllBytes(), UTF_8);
    }

    assertThat(response).startsWith("HTTP/1.1 400").contains("VALIDATION_FAILED");
    assertBalance(alice, 500, 0);
  }

  @ParameterizedTest
  @EnumSource
  void aMissingKeyIsRefused(Endpoint endpoint) {
    Call call = endpoint.prepare(this, 40);
    List<Object> before = everything();

    refused(send(postRequest(call.token(), call.path(), call.body())), 400, "MISSING_HEADER");
    assertThat(everything()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"k", "a key, with a comma ~!"})
  void unusualKeysThatAreAllowed(String key) {
    String full = key + "x".repeat(255 - key.length());
    for (String usable : List.of(key, full)) {
      HttpResponse<String> first = post(alice, "/v1/transfers", usable, payment(bob, 1));
      ok(first);
      assertSame(post(alice, "/v1/transfers", usable, payment(bob, 1)), first);
    }
    assertBalance(bob, 2, 0);
  }

  // Repeated because the requests overlap differently each time.
  @RepeatedTest(5)
  void simultaneousDuplicatesMoveMoneyOnce() throws Exception {
    int requests = 20;
    String key = newKey();
    CyclicBarrier start = new CyclicBarrier(requests);
    List<HttpResponse<String>> answers = new ArrayList<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(requests)) {
      List<Future<HttpResponse<String>>> running = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        running.add(
            threads.submit(() -> {
              start.await();
              return post(alice, "/v1/transfers", key, payment(bob, 100));
            }));
      }
      for (Future<HttpResponse<String>> answer : running) {
        answers.add(answer.get());
      }
    }

    answers.forEach(answer -> {
      ok(answer);
      assertSame(answer, answers.getFirst());
    });
    assertBalance(alice, 400, 0);
    assertBalance(bob, 100, 0);
  }

  // --- Requests that are refused ---

  @Test
  void refusedTransfersAndHolds() {
    for (String path : List.of("/v1/transfers", "/v1/holds")) {
      refused(post(alice, path, newKey(), payment(bob, 501)), 422, "INSUFFICIENT_FUNDS");
      refused(post(alice, path, newKey(), payment(alice, 1)), 422, "SAME_ACCOUNT");
      refused(
          post(alice, path, newKey(), payment(bob, 1).replace("USD", "EUR")),
          422,
          "CURRENCY_MISMATCH");
      refused(post(alice, path, newKey(), payment(bob, Long.MAX_VALUE)), 422, "INSUFFICIENT_FUNDS");
    }
    assertBalance(alice, 500, 0);
  }

  @Test
  void refusedRefunds() {
    UUID transfer = transfer(100);
    String path = "/v1/transfers/" + transfer + "/refunds";

    refused(post(bob, path, newKey(), amount(101)), 422, "REFUND_EXCEEDS_TRANSFER");
    refused(post(alice, path, newKey(), amount(1)), 404, "TRANSFER_NOT_FOUND");
    refused(
        post(bob, path.replace(transfer.toString(), newKey()), newKey(), amount(1)),
        404,
        "TRANSFER_NOT_FOUND");
    ok(post(bob, "/v1/transfers", newKey(), payment(alice, 100)));
    refused(post(bob, path, newKey(), amount(1)), 422, "INSUFFICIENT_FUNDS");

    UUID reversed = transfer(100);
    ok(send(reversal(operator, latestEntry(alice))));
    refused(
        post(bob, "/v1/transfers/" + reversed + "/refunds", newKey(), amount(1)),
        422,
        "ALREADY_REVERSED");
  }

  @Test
  void refusedCapturesAndReleases() throws SQLException {
    String active = "/v1/holds/" + hold(100);
    refused(post(bob, active + "/capture", newKey(), amount(101)), 422, "CAPTURE_EXCEEDS_HOLD");
    refused(post(alice, active + "/capture", newKey(), amount(1)), 404, "HOLD_NOT_FOUND");
    refused(post(alice, active + "/release", newKey(), null), 404, "HOLD_NOT_FOUND");

    ok(post(bob, active + "/release", newKey(), null));
    refused(post(bob, active + "/capture", newKey(), amount(1)), 422, "HOLD_NOT_ACTIVE");
    refused(post(bob, active + "/release", newKey(), null), 422, "HOLD_NOT_ACTIVE");

    String overdue = "/v1/holds/" + overdueHold(alice, bob, 100);
    refused(post(bob, overdue + "/capture", newKey(), amount(1)), 422, "HOLD_EXPIRED");
    refused(post(bob, overdue + "/release", newKey(), null), 422, "HOLD_EXPIRED");
  }

  @Test
  void refusedReversals() {
    UUID transfer = transfer(100);
    String entry = latestEntry(alice);
    ok(post(bob, "/v1/transfers/" + transfer + "/refunds", newKey(), amount(1)));
    refused(send(reversal(operator, entry)), 422, "ALREADY_REFUNDED");
    refused(send(reversal(operator, latestEntry(alice))), 422, "ENTRY_NOT_REVERSIBLE");

    transfer(100);
    String second = latestEntry(alice);
    ok(send(reversal(operator, second)));
    refused(send(reversal(operator, second)), 422, "ALREADY_REVERSED");

    transfer(100);
    String third = latestEntry(alice);
    ok(post(bob, "/v1/transfers", newKey(), payment(alice, 150)));
    refused(send(reversal(operator, third)), 422, "REVERSAL_INSUFFICIENT_FUNDS");
  }

  @Test
  void anUnknownRecipientIsNotStoredUnderTheKey() {
    UUID id = UUID.randomUUID();
    String username = "late_" + id.toString().substring(0, 8);
    String body = payment(bob, 40).replace(bob.username(), username);
    for (String path : List.of("/v1/transfers", "/v1/holds")) {
      refused(post(alice, path, "to-" + path, body), 404, "RECIPIENT_NOT_FOUND");
    }

    ok(get("/v1/me", TestIssuer.token(id, username, "Late Example")));

    for (String path : List.of("/v1/transfers", "/v1/holds")) {
      ok(post(alice, path, "to-" + path, body));
    }
  }

  @Test
  void someoneWithoutAProfileIsToldToOpenOne() {
    UUID id = UUID.randomUUID();
    String token = TestIssuer.token(id, "new_" + id.toString().substring(0, 8), "New Example");
    String missing = UUID.randomUUID().toString();
    String key = newKey();
    for (Call call :
        List.of(
            new Call(token, "/v1/deposits", amount(1)),
            new Call(token, "/v1/transfers", payment(bob, 1)),
            new Call(token, "/v1/holds", payment(bob, 1)),
            new Call(token, "/v1/transfers/" + missing + "/refunds", amount(1)),
            new Call(token, "/v1/holds/" + missing + "/capture", amount(1)),
            new Call(token, "/v1/holds/" + missing + "/release", null))) {
      refused(send(call, key), 422, "PROFILE_REQUIRED");
    }
    for (String path :
        List.of(
            "/v1/transfers/" + missing,
            "/v1/holds/" + missing,
            "/v1/accounts/" + missing,
            "/v1/accounts/" + missing + "/activity")) {
      refused(get(path, token), 422, "PROFILE_REQUIRED");
    }

    ok(get("/v1/me", token));
    ok(send(new Call(token, "/v1/deposits", amount(1)), key)); // the key was never stored
  }

  // --- Reading ---

  @Test
  void strangersCannotTellARealIdFromAMissingOne() {
    User mallory = newUser("Mallory");
    HttpResponse<String> missing = get(mallory, "/v1/transfers/" + UUID.randomUUID());
    refused(missing, 404, "NOT_FOUND");

    assertSame(get(mallory, "/v1/transfers/" + transfer(100)), missing);
    assertSame(get(mallory, "/v1/holds/" + hold(100)), missing);
    assertSame(get(mallory, "/v1/holds/" + UUID.randomUUID()), missing);
    assertSame(get(mallory, "/v1/accounts/" + alice.account()), missing);
    assertSame(get(mallory, "/v1/accounts/" + UUID.randomUUID()), missing);
  }

  @Test
  void anOverdueHoldReadsAsExpiredBeforeTheJobHasRun() throws SQLException {
    UUID hold = overdueHold(alice, bob, 100);

    for (User side : List.of(alice, bob)) {
      assertThat(ok(get(side, "/v1/holds/" + hold))).containsEntry("status", "EXPIRED");
    }
    assertThat(
            jdbc.sql("SELECT status FROM holds WHERE id = :id")
                .param("id", hold)
                .query(String.class)
                .single())
        .isEqualTo("ACTIVE");
    assertBalance(alice, 500, 100); // not spendable until the job gives it back
  }

  // --- Bodies ---

  static Stream<Arguments> unacceptableAmounts() {
    return Stream.of(
        arguments("1.5", "MALFORMED_REQUEST"),
        arguments("2500.0", "MALFORMED_REQUEST"),
        arguments("1e3", "MALFORMED_REQUEST"),
        arguments("\"2500\"", "MALFORMED_REQUEST"),
        arguments("\"\"", "MALFORMED_REQUEST"),
        arguments("true", "MALFORMED_REQUEST"),
        arguments("[25]", "MALFORMED_REQUEST"),
        arguments("{}", "MALFORMED_REQUEST"),
        arguments("9223372036854775808", "MALFORMED_REQUEST"),
        arguments("25, \"amountMinor\": 25", "MALFORMED_REQUEST"),
        arguments("25, \"note\": \"hi\"", "MALFORMED_REQUEST"),
        arguments("25, \"callerId\": \"" + UUID.randomUUID() + "\"", "MALFORMED_REQUEST"),
        arguments("25, \"fromAccountId\": \"" + UUID.randomUUID() + "\"", "MALFORMED_REQUEST"),
        arguments("null", "VALIDATION_FAILED"),
        arguments("0", "VALIDATION_FAILED"),
        arguments("-25", "VALIDATION_FAILED"));
  }

  @ParameterizedTest
  @MethodSource("unacceptableAmounts")
  void anAmountThatIsNotAPositiveWholeNumberIsRefusedEverywhere(String amount, String code) {
    refusedWithBody(
        code, body -> body.replace("\"amountMinor\": 40", "\"amountMinor\": " + amount));
  }

  static Stream<Arguments> unacceptableBodies() {
    return Stream.of(
        arguments("", "MALFORMED_REQUEST"),
        arguments("null", "MALFORMED_REQUEST"),
        arguments("[]", "MALFORMED_REQUEST"),
        arguments("{\"amountMinor\": ", "MALFORMED_REQUEST"),
        arguments("{} {}", "MALFORMED_REQUEST"),
        arguments("{}", "VALIDATION_FAILED"));
  }

  @ParameterizedTest
  @MethodSource("unacceptableBodies")
  void anUnreadableBodyIsRefusedEverywhere(String replacement, String code) {
    refusedWithBody(code, body -> replacement);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"usd\"", "\"US\"", "\"USDT\"", "\"\"", "null", "840", "true"})
  void aCurrencyThatIsNotThreeCapitalLettersIsRefusedEverywhere(String currency) {
    String code = currency.matches("\\d+|true") ? "MALFORMED_REQUEST" : "VALIDATION_FAILED";
    refusedWithBody(code, body -> body.replace("\"USD\"", currency));
  }

  @Test
  void aMissingAmountOrCurrencyIsRefusedEverywhere() {
    refusedWithBody("VALIDATION_FAILED", body -> body.replace("\"amountMinor\": 40, ", ""));
    refusedWithBody("VALIDATION_FAILED", body -> body.replace(", \"currency\": \"USD\"", ""));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"@bob\"", "\"Bob_Example\"", "\"\"", "\"b\"", "null", "12345"})
  void aUsernameThatNobodyCanHaveIsRefused(String username) {
    String body = payment(bob, 40).replace("\"" + bob.username() + "\"", username);
    String code = username.equals("12345") ? "MALFORMED_REQUEST" : "VALIDATION_FAILED";
    for (String path : List.of("/v1/transfers", "/v1/holds")) {
      refused(post(alice, path, newKey(), body), 400, code);
    }
  }

  @Test
  void aDepositHasALimit() {
    long most = DepositController.MAX_DEPOSIT;
    refused(post(alice, "/v1/deposits", newKey(), amount(most + 1)), 400, "VALIDATION_FAILED");
    ok(post(alice, "/v1/deposits", newKey(), amount(most)));

    assertBalance(alice, 500 + most, 0);
  }

  @Test
  void aBodyThatIsTooLargeIsRefusedWhetherOrNotItSaysSo() {
    String large = " ".repeat(8 * 1024) + amount(40);
    HttpRequest.Builder unannounced =
        request("/v1/deposits", alice.token())
            .header("Content-Type", "application/json")
            .header(KEY, newKey())
            .POST(
                BodyPublishers.ofInputStream(
                    () -> new ByteArrayInputStream(large.getBytes(UTF_8))));

    refused(post(alice, "/v1/deposits", newKey(), large), 413, "PAYLOAD_TOO_LARGE");
    refused(send(unannounced), 413, "PAYLOAD_TOO_LARGE");
    ok(post(alice, "/v1/deposits", newKey(), " ".repeat(8 * 1024 - 100) + amount(40)));
    assertBalance(alice, 540, 0);
  }

  @Test
  void anIdThatIsNotAUuidIsRefused() {
    refused(
        send(postRequest(bob.token(), "/v1/holds/7/release", null).header(KEY, "k")),
        400,
        "MALFORMED_REQUEST");
    refused(get("/v1/transfers/7", bob.token()), 400, "MALFORMED_REQUEST");
  }

  // --- Helpers ---

  /** Every endpoint with a body refuses this change to a valid one, and nothing is stored. */
  private void refusedWithBody(String code, UnaryOperator<String> change) {
    for (Endpoint endpoint : Endpoint.values()) {
      if (!endpoint.hasBody) {
        continue;
      }
      Call call = endpoint.prepare(this, 40);
      List<Object> before = everything();
      Call changed = new Call(call.token(), call.path(), change.apply(call.body()));
      assertThat(changed.body()).isNotEqualTo(call.body());

      refused(send(changed, newKey()), 400, code);
      assertThat(everything()).as(endpoint.name()).isEqualTo(before);
    }
  }

  private HttpResponse<String> send(Call call, String key) {
    return send(postRequest(call.token(), call.path(), call.body()).header(KEY, key));
  }

  private HttpRequest.Builder reversal(String token, String entry) {
    return postRequest(token, "/v1/entries/" + entry + "/reversal", null).header(KEY, newKey());
  }

  private UUID transfer(long cents) {
    HttpResponse<String> response = post(alice, "/v1/transfers", newKey(), payment(bob, cents));
    ok(response);
    return UUID.fromString(JsonPath.read(response.body(), "$.transferId"));
  }

  private UUID hold(long cents) {
    HttpResponse<String> response = post(alice, "/v1/holds", newKey(), payment(bob, cents));
    ok(response);
    return UUID.fromString(JsonPath.read(response.body(), "$.holdId"));
  }

  /** Finishes every active hold, and changes both balances. */
  private void changeEverythingElse() {
    jdbc.sql("SELECT id FROM holds WHERE payer_account_id = :alice AND status = 'ACTIVE'")
        .param("alice", alice.account())
        .query(UUID.class)
        .list()
        .forEach(hold -> ok(post(bob, "/v1/holds/" + hold + "/release", newKey(), null)));
    ok(post(alice, "/v1/transfers", newKey(), payment(bob, 7)));
  }

  /** What Alice and Bob have, and how many keys, postings and holds there are for them. */
  private List<Object> everything() {
    return jdbc
        .sql(
            """
            SELECT b.balance_minor, b.held_minor,
                   (SELECT count(*) FROM postings p WHERE p.account_id = a.id) AS postings,
                   (SELECT count(*) FROM holds h WHERE h.payer_account_id = a.id) AS holds,
                   (SELECT count(*) FROM idempotency_keys k WHERE k.caller_id = a.owner_id) AS keys
              FROM accounts a JOIN account_balances b ON b.account_id = a.id
             WHERE a.id IN (:alice, :bob)
             ORDER BY a.id
            """)
        .param("alice", alice.account())
        .param("bob", bob.account())
        .query()
        .listOfRows()
        .stream()
        .<Object>map(row -> row)
        .toList();
  }

  private static void assertSame(HttpResponse<String> actual, HttpResponse<String> expected) {
    assertThat(actual.statusCode()).as(actual.body()).isEqualTo(expected.statusCode());
    assertThat(actual.body()).isEqualTo(expected.body());
  }
}
