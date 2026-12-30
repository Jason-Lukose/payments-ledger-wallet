package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The limits that production has, over real HTTP. Every request here comes from one address. */
class RateLimitIT extends RateLimitTestBase {

  private User alice;
  private User bob;

  @BeforeEach
  void people() {
    alice = newUser("Alice");
    bob = newUser("Bob");
  }

  @Test
  void overTheLimitNothingMovesAndTheSameKeyWorksLater() {
    for (int i = 0; i < MONEY_BURST; i++) {
      ok(deposit(alice, newKey()));
    }
    String key = newKey();

    refusedFor(MONEY_INTERVAL, deposit(alice, key));
    assertBalance(alice, MONEY_BURST, 0);
    assertThat(timesStored(key)).isZero();

    // Still too early, by the smallest possible time. The answer is rounded up, never down to 0.
    letPass(MONEY_INTERVAL.minusNanos(1));
    refusedFor(Duration.ofSeconds(1), deposit(alice, key));

    letPass(Duration.ofNanos(1));
    ok(deposit(alice, key));
    assertBalance(alice, MONEY_BURST + 1, 0);
    assertThat(timesStored(key)).isEqualTo(1);
    refusedFor(MONEY_INTERVAL, deposit(alice, newKey())); // only one came back
  }

  @Test
  void waitingAsLongAsToldIsAlwaysEnough() {
    useUpMoney(alice);
    letPass(Duration.ofMillis(700));

    HttpResponse<String> refused = deposit(alice, newKey());

    refusedFor(Duration.ofSeconds(3), refused); // 2.3 seconds, rounded up
    letPass(Duration.ofSeconds(Long.parseLong(retryAfter(refused))));
    ok(deposit(alice, newKey()));
  }

  @Test
  void anotherUserIsNotAffected() {
    useUpMoney(alice);
    refusedFor(MONEY_INTERVAL, deposit(alice, newKey()));

    for (int i = 0; i < MONEY_BURST; i++) {
      ok(deposit(bob, newKey()));
    }
  }

  @Test
  void simultaneousRequestsCannotExceedTheLimit() throws Exception {
    int requests = 4 * MONEY_BURST;
    CyclicBarrier start = new CyclicBarrier(requests);
    List<Integer> statuses = new ArrayList<>();
    try (ExecutorService clients = Executors.newFixedThreadPool(requests)) {
      List<Future<Integer>> answers =
          clients.invokeAll(
              Collections.nCopies(
                  requests,
                  () -> {
                    start.await();
                    return deposit(alice, newKey()).statusCode();
                  }));
      for (Future<Integer> answer : answers) {
        statuses.add(answer.get());
      }
    }

    assertThat(statuses).containsOnly(200, 429);
    assertThat(Collections.frequency(statuses, 200)).isEqualTo(MONEY_BURST);
    assertBalance(alice, MONEY_BURST, 0);
  }

  @Test
  void lookupsAndMoneyHaveSeparateAllowances() {
    for (int i = 0; i < LOOKUP_BURST; i++) {
      // Unknown names count as well: they are what someone guessing usernames would send.
      assertThat(lookUp(alice, i % 2 == 0 ? bob.username() : "nobody_here").statusCode())
          .isIn(200, 404);
    }
    refusedFor(LOOKUP_INTERVAL, lookUp(alice, bob.username()));
    // HEAD runs the same lookup, and its status alone gives the answer away.
    HttpResponse<String> head =
        send(
            request("/v1/recipients/" + bob.username(), alice.token())
                .method("HEAD", BodyPublishers.noBody()));
    assertThat(head.statusCode()).isEqualTo(429);

    for (int i = 0; i < MONEY_BURST; i++) {
      ok(deposit(alice, newKey()));
    }
    refusedFor(MONEY_INTERVAL, deposit(alice, newKey()));
    ok(lookUp(bob, alice.username()));

    letPass(LOOKUP_INTERVAL);
    ok(lookUp(alice, bob.username()));
  }

  @Test
  void otherReadsAreNotLimited() {
    useUpMoney(alice);
    for (int i = 0; i < 5 * MONEY_BURST; i++) {
      ok(get(alice, "/v1/me"));
      ok(get(alice, "/v1/accounts/" + alice.account()));
    }
  }

  // Each of these names Alice, but was not signed by the issuer.
  @Test
  void requestsWithoutAValidTokenDoNotUseUpAnyonesAllowance() {
    String forged =
        TestIssuer.sign(
            TestIssuer.claims(alice.id(), alice.username(), alice.displayName()),
            TestIssuer.newKey(TestIssuer.KEY.getKeyID()));
    for (int i = 0; i < 2 * MONEY_BURST; i++) {
      refused(
          send(postRequest(forged, "/v1/deposits", amount(1)).header(KEY, newKey())),
          401,
          "UNAUTHENTICATED");
    }

    for (int i = 0; i < MONEY_BURST; i++) {
      ok(deposit(alice, newKey()));
    }
  }

  @Test
  void malformedRequestsAndReplaysCount() {
    String key = newKey();
    for (int i = 0; i < MONEY_BURST / 2; i++) {
      refused(post(alice, "/v1/deposits", newKey(), "{"), 400, "MALFORMED_REQUEST");
      ok(deposit(alice, key));
    }

    refusedFor(MONEY_INTERVAL, deposit(alice, key));
    assertBalance(alice, 1, 0);
  }

  @Test
  void everyPostIsLimited() throws Exception {
    String operator = TestIssuer.operatorToken();
    for (int i = 0; i < MONEY_BURST; i++) {
      send(postRequest(operator, "/v1/deposits", "{").header(KEY, newKey()));
    }
    Map<String, Map<String, Object>> paths =
        JsonPath.read(Files.readString(Path.of("openapi.json")), "$.paths");
    List<String> posts =
        paths.keySet().stream().filter(p -> paths.get(p).containsKey("post")).toList();
    assertThat(posts).hasSizeGreaterThanOrEqualTo(7);

    for (String path : posts) {
      String url = path.replace("{id}", UUID.randomUUID().toString());
      refusedFor(MONEY_INTERVAL, send(postRequest(operator, url, null).header(KEY, newKey())));
    }
  }

  private HttpResponse<String> deposit(User user, String key) {
    return post(user, "/v1/deposits", key, amount(1));
  }

  private HttpResponse<String> lookUp(User user, String username) {
    return get("/v1/recipients/" + username, user.token());
  }

  private void useUpMoney(User user) {
    for (int i = 0; i < MONEY_BURST; i++) {
      ok(deposit(user, newKey()));
    }
  }

  private static void refusedFor(Duration wait, HttpResponse<String> response) {
    refused(response, 429, "TOO_MANY_REQUESTS");
    assertThat(retryAfter(response)).isEqualTo(Long.toString(wait.toSeconds()));
  }

  private static String retryAfter(HttpResponse<String> response) {
    return response.headers().firstValue("Retry-After").orElseThrow();
  }

  private int timesStored(String key) {
    return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE idempotency_key = :key")
        .param("key", key)
        .query(Integer.class)
        .single();
  }
}
