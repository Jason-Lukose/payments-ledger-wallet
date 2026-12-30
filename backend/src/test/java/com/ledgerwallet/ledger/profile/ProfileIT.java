package com.ledgerwallet.ledger.profile;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Creating a profile and wallet at first sign-in, and looking up a recipient. */
class ProfileIT extends ApiTestBase {

  @Autowired JdbcClient jdbc;

  private final UUID subject = UUID.randomUUID();
  private final String username = randomUsername();

  @Test
  void theFirstRequestCreatesAProfileAndAnEmptyUsdWallet() {
    Map<String, Object> me = me(TestIssuer.token(subject, username, "Tess Example"));

    assertThat(me)
        .containsOnlyKeys("username", "displayName", "accountId", "currency")
        .containsEntry("username", username)
        .containsEntry("displayName", "Tess Example")
        .containsEntry("currency", "USD");
    assertThat(
            jdbc.sql(
                    """
                    SELECT a.owner_id = :subject AND a.kind = 'CUSTOMER' AND b.balance_minor = 0
                      FROM accounts a JOIN account_balances b ON b.account_id = a.id
                     WHERE a.id = CAST(:account AS uuid)
                    """)
                .param("subject", subject)
                .param("account", me.get("accountId"))
                .query(Boolean.class)
                .single())
        .isTrue();
  }

  @Test
  void laterRequestsReturnTheSameWallet() {
    String token = TestIssuer.token(subject, username, "Tess Example");

    assertThat(me(token)).isEqualTo(me(token));
    assertCreated(1);
  }

  // Repeated because the requests overlap differently each time.
  @RepeatedTest(10)
  void simultaneousFirstRequestsCreateOneWallet() throws Exception {
    int requests = 20;
    String token = TestIssuer.token(subject, username, "Tess Example");
    CyclicBarrier start = new CyclicBarrier(requests);
    List<Map<String, Object>> answers = new ArrayList<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(requests)) {
      List<Future<Map<String, Object>>> running = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        running.add(
            threads.submit(() -> {
              start.await();
              return me(token);
            }));
      }
      for (Future<Map<String, Object>> answer : running) {
        answers.add(answer.get());
      }
    }

    assertThat(answers).hasSize(requests).containsOnly(answers.getFirst());
    assertCreated(1);
  }

  @Test
  void namesThatChangeInTheTokenLaterAreIgnored() {
    Map<String, Object> first = me(TestIssuer.token(subject, username, "Tess Example"));

    assertThat(me(TestIssuer.token(subject, randomUsername(), "Someone Else"))).isEqualTo(first);
    assertThat(recipient(username).body()).contains("Tess Example").doesNotContain("Someone Else");
  }

  @Test
  void aUserWithoutADisplayNameIsShownByUsername() {
    String token = TestIssuer.sign(TestIssuer.claims(subject, username, null));

    assertThat(me(token)).containsEntry("displayName", username);
  }

  @Test
  void aUsernameThatAnotherUserHasIsRefused() {
    me(TestIssuer.token(UUID.randomUUID(), username, "First User"));

    HttpResponse<String> second = get("/v1/me", TestIssuer.token(subject, username, "Second User"));

    assertError(second, 409, "USERNAME_TAKEN");
    assertCreated(0);
    assertThat(recipient(username).body()).contains("First User");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ab", "tess.example", "tess@example", "Tess", "tess\n", ""})
  void aUsernameThatTheDatabaseWouldRefuseIsATypedError(String unusable) {
    assertError(
        get("/v1/me", TestIssuer.token(subject, unusable, "Tess Example")),
        422,
        "PROFILE_NOT_ALLOWED");
    assertCreated(0);
  }

  @Test
  void theDisplayNameLimitCountsCharactersAsTheDatabaseDoes() {
    String emoji = "\uD83D\uDE00";
    assertError(
        get("/v1/me", TestIssuer.token(subject, username, emoji.repeat(81))),
        422,
        "PROFILE_NOT_ALLOWED");
    assertError(
        get("/v1/me", TestIssuer.token(subject, username, " ")), 422, "PROFILE_NOT_ALLOWED");
    assertCreated(0);

    assertThat(me(TestIssuer.token(subject, username, emoji.repeat(80))))
        .containsEntry("displayName", emoji.repeat(80));
  }

  @Test
  void aLookupRevealsOnlyTheNames() {
    me(TestIssuer.token(subject, username, "Tess Example"));

    for (String typed : List.of(username, username.toUpperCase(Locale.ROOT))) {
      HttpResponse<String> response = recipient(typed);
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
          .isEqualTo(Map.of("username", username, "displayName", "Tess Example"));
    }
  }

  @Test
  void aLookupNeedsTheWholeUsername() {
    me(TestIssuer.token(subject, username, "Tess Example"));

    for (String part : List.of(username.substring(0, 10), "_".repeat(username.length()))) {
      assertError(recipient(part), 404, "NOT_FOUND");
    }
  }

  @Test
  void someoneWhoNeverSignedInCannotBeFound() {
    assertError(recipient(username), 404, "NOT_FOUND");
  }

  private Map<String, Object> me(String token) {
    HttpResponse<String> response = get("/v1/me", token);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JsonPath.read(response.body(), "$");
  }

  private HttpResponse<String> recipient(String name) {
    return get("/v1/recipients/" + name, TestIssuer.token(UUID.randomUUID(), "sender", "Sender"));
  }

  /** Counts by owner, so a wallet that no profile points to is noticed too. */
  private void assertCreated(int expected) {
    for (String query :
        List.of(
            "SELECT count(*) FROM profiles WHERE subject = :subject",
            "SELECT count(*) FROM accounts WHERE owner_id = :subject",
            "SELECT count(*) FROM account_balances b JOIN accounts a ON a.id = b.account_id"
                + " WHERE a.owner_id = :subject")) {
      assertThat(jdbc.sql(query).param("subject", subject).query(Integer.class).single())
          .as(query)
          .isEqualTo(expected);
    }
  }

  private static void assertError(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo(code);
  }

  private static String randomUsername() {
    return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
  }
}
