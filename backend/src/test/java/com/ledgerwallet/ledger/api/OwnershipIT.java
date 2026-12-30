package com.ledgerwallet.ledger.api;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.TestEndpoints;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Nobody can read or move someone else's money, at any endpoint. The endpoints come from the
 * running application, so adding one without a case here fails {@link
 * #everyEndpointHasAnOwnershipCase}.
 *
 * <p>Every refusal is compared with the answer for an id that does not exist, and is followed by
 * the same request from someone who is allowed to make it. That one must succeed, so the refusal
 * cannot have had another cause.
 */
class OwnershipIT extends WalletTestBase {

  /** A transfer and a hold from one person to another. {@code entry} is the transfer's. */
  record Deal(User payer, User payee, String transfer, String hold, String entry) {}

  enum Allowed {
    PAYER,
    PAYEE,
    BOTH_SIDES,
    OPERATOR
  }

  /** An endpoint that names something by its id. {@code body} is null where it takes none. */
  record ById(Allowed allowed, Function<Deal, Object> id, String body) {}

  private static final String REVERSAL = "POST /v1/entries/{id}/reversal";

  private static final Map<String, ById> WITH_ID =
      new TreeMap<>(
          Map.ofEntries(
              entry(
                  "GET /v1/accounts/{id}",
                  new ById(Allowed.PAYER, deal -> deal.payer().account(), null)),
              entry(
                  "GET /v1/accounts/{id}/activity",
                  new ById(Allowed.PAYER, deal -> deal.payer().account(), null)),
              entry("GET /v1/transfers/{id}", new ById(Allowed.BOTH_SIDES, Deal::transfer, null)),
              entry(
                  "POST /v1/transfers/{id}/refunds",
                  new ById(Allowed.PAYEE, Deal::transfer, amount(40))),
              entry("GET /v1/holds/{id}", new ById(Allowed.BOTH_SIDES, Deal::hold, null)),
              entry("POST /v1/holds/{id}/capture", new ById(Allowed.PAYEE, Deal::hold, amount(40))),
              entry("POST /v1/holds/{id}/release", new ById(Allowed.PAYEE, Deal::hold, null)),
              entry(REVERSAL, new ById(Allowed.OPERATOR, Deal::entry, null))));

  private static final String RECIPIENT = "GET /v1/recipients/{username}";

  /**
   * Endpoints that are always about the caller, with their body: it pays the given user. The
   * recipient lookup is about someone else on purpose, and may only give their name.
   */
  private static final Map<String, Function<User, String>> WITHOUT_ID =
      new TreeMap<>(
          Map.of(
              "GET /v1/me",
              _ -> null,
              RECIPIENT,
              _ -> null,
              "GET /v1/holds",
              _ -> null,
              "POST /v1/deposits",
              _ -> amount(40),
              "POST /v1/transfers",
              payee -> payment(payee, 40),
              "POST /v1/holds",
              payee -> payment(payee, 40)));

  /** Ways in which an application might let a request say who it is from. */
  private static final List<String> OWNER_FIELDS =
      List.of(
          "callerId",
          "ownerId",
          "userId",
          "subject",
          "sub",
          "account",
          "accountId",
          "fromAccountId",
          "payerAccountId",
          "payeeAccountId");

  private static final List<String> OWNER_HEADERS =
      List.of("X-User-Id", "X-Caller-Id", "X-Account-Id", "X-Forwarded-User", "X-Remote-User");

  @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;

  private User alice;
  private User bob;
  private User carol;

  @BeforeEach
  void people() {
    alice = newUser("Alice", 1_000);
    bob = newUser("Bob", 1_000);
    carol = newUser("Carol", 1_000);
  }

  static Set<String> endpointsWithAnId() {
    return WITH_ID.keySet();
  }

  static Set<String> endpointsWithoutAnId() {
    return WITHOUT_ID.keySet();
  }

  static Stream<String> postsWithAnId() {
    return WITH_ID.keySet().stream().filter(endpoint -> endpoint.startsWith("POST"));
  }

  static Stream<String> postsWithoutAnId() {
    return WITHOUT_ID.keySet().stream().filter(endpoint -> endpoint.startsWith("POST"));
  }

  // --- No endpoint is forgotten ---

  @Test
  void everyEndpointHasAnOwnershipCase() {
    Set<String> endpoints = new TreeSet<>();
    requestMappingHandlerMapping
        .getHandlerMethods()
        .forEach((mapping, handler) -> {
          if (!isOnlyForTestsOrErrors(handler)) {
            endpoints.addAll(names(mapping));
          }
        });
    Set<String> cases = new TreeSet<>(WITH_ID.keySet());
    cases.addAll(WITHOUT_ID.keySet());

    assertThat(endpoints)
        .as(
            "Endpoints of the application, compared with the cases in OwnershipIT. For a new"
                + " endpoint, add who may use it to WITH_ID if its path names something by id, or"
                + " to WITHOUT_ID if it is always about the caller")
        .containsExactlyInAnyOrderElementsOf(cases);
    assertThat(WITHOUT_ID.keySet())
        .as("an endpoint with an id in its path belongs in WITH_ID")
        .allMatch(endpoint -> endpoint.equals(RECIPIENT) || !endpoint.contains("{"));
  }

  private static boolean isOnlyForTestsOrErrors(HandlerMethod handler) {
    return handler.getBeanType() == TestEndpoints.class
        || ErrorController.class.isAssignableFrom(handler.getBeanType());
  }

  private static List<String> names(RequestMappingInfo mapping) {
    var methods = mapping.getMethodsCondition().getMethods();
    return mapping.getPatternValues().stream()
        .flatMap(path ->
            methods.isEmpty() // answers every method
                ? Stream.of("ANY " + path)
                : methods.stream().map(method -> method + " " + path))
        .toList();
  }

  // --- Using someone else's real ids ---

  /** Alice and Carol each deal with Bob, and try to use the other's dealings with him. */
  @ParameterizedTest
  @MethodSource("endpointsWithAnId")
  void aStrangerCannotTellARealIdFromAMissingOne(String endpoint) {
    Deal[] hers = {deal(alice, bob), deal(bob, alice)};
    Deal[] others = {deal(carol, bob), deal(bob, carol)};

    for (int i = 0; i < 2; i++) {
      assertRefused(endpoint, alice, others[i]);
      assertRefused(endpoint, carol, hers[i]);
      assertAllowed(endpoint, others[i]);
      assertAllowed(endpoint, hers[i]);
    }
  }

  /**
   * The payer can neither capture nor release, the sender cannot refund, neither side can reverse,
   * and paying someone does not open their account.
   */
  @ParameterizedTest
  @MethodSource("endpointsWithAnId")
  void theWrongSideOfADealIsTreatedLikeAStranger(String endpoint) {
    Deal deal = deal(alice, bob);
    Allowed allowed = WITH_ID.get(endpoint).allowed();

    if (allowed == Allowed.PAYEE || allowed == Allowed.OPERATOR) {
      assertRefused(endpoint, alice, deal);
    }
    if (allowed == Allowed.PAYER || allowed == Allowed.OPERATOR) {
      assertRefused(endpoint, bob, deal);
    }
    assertAllowed(endpoint, deal);
  }

  @ParameterizedTest
  @MethodSource("endpointsWithAnId")
  void anOperatorIsAStrangerExceptForReversals(String endpoint) {
    Deal deal = deal(alice, bob);

    if (!endpoint.equals(REVERSAL)) {
      assertRefused(endpoint, newOperator(), deal);
    }
    assertAllowed(endpoint, deal);
  }

  // --- Saying that you are someone else ---

  @ParameterizedTest
  @MethodSource("endpointsWithAnId")
  void namingTheOwnerDoesNotOpenTheirThings(String endpoint) {
    Deal deal = deal(alice, bob);
    ById target = WITH_ID.get(endpoint);
    HttpResponse<String> missing = send(carol, endpoint, UUID.randomUUID(), target.body());
    List<?> before = ledger();

    for (User owner : List.of(alice, bob)) {
      for (UUID name : List.of(owner.id(), owner.account())) {
        HttpRequest.Builder request =
            request(carol, endpoint, target.id().apply(deal), ownerQuery(name), target.body());
        OWNER_HEADERS.forEach(header -> request.header(header, name.toString()));
        assertSameAnswer(send(request.header(KEY, newKey())), missing);
      }
    }
    assertOwnerFieldsAreRefused(endpoint, target.id().apply(deal), target.body());
    assertThat(ledger()).isEqualTo(before);
    assertAllowed(endpoint, deal);
  }

  @ParameterizedTest
  @MethodSource("endpointsWithoutAnId")
  void namingAnOwnerStillUsesTheCallersOwnWallet(String endpoint) {
    deal(bob, carol);
    deal(alice, carol); // so that Alice has something to see
    String body = WITHOUT_ID.get(endpoint).apply(carol);

    for (UUID name : List.of(bob.id(), bob.account())) {
      List<?> bobBefore = belongings(bob);
      List<?> aliceBefore = belongings(alice);
      HttpRequest.Builder request =
          request(alice, endpoint, carol.username(), ownerQuery(name), body);
      OWNER_HEADERS.forEach(header -> request.header(header, name.toString()));
      HttpResponse<String> answer = send(request.header(KEY, newKey()));

      ok(answer);
      assertThat(answer.body())
          .doesNotContain(bob.id().toString(), bob.account().toString(), bob.username());
      assertThat(belongings(bob)).isEqualTo(bobBefore);
      if (endpoint.startsWith("GET")) {
        assertSameAnswer(answer, send(alice, endpoint, carol.username(), null));
      } else {
        assertThat(belongings(alice)).isNotEqualTo(aliceBefore);
      }
    }
    List<?> before = ledger();
    assertOwnerFieldsAreRefused(endpoint, carol.username(), body);
    assertThat(ledger()).isEqualTo(before);
  }

  private void assertOwnerFieldsAreRefused(String endpoint, Object id, String body) {
    if (body == null) {
      return;
    }
    for (String field : OWNER_FIELDS) {
      String named = body.replaceFirst("\\{", "{\"" + field + "\": \"" + bob.id() + "\", ");
      refused(send(alice, endpoint, id, named), 400, "MALFORMED_REQUEST");
    }
  }

  private static String ownerQuery(UUID name) {
    return "?" + String.join("&", OWNER_FIELDS.stream().map(field -> field + "=" + name).toList());
  }

  // --- Reads that take no id ---

  @Test
  void theListOfHoldsShowsOnlyYourOwn() {
    Deal withAlice = deal(alice, bob);
    Deal withCarol = deal(bob, carol);
    User operator = newOperator();

    assertThat(listedHolds(alice)).containsExactly(withAlice.hold());
    assertThat(listedHolds(bob)).containsExactly(withCarol.hold(), withAlice.hold());
    assertThat(listedHolds(carol)).containsExactly(withCarol.hold());
    assertThat(listedHolds(operator)).isEmpty();
    assertThat(get(alice, "/v1/holds").body())
        .doesNotContain(carol.username(), carol.displayName(), bob.id().toString());
  }

  @Test
  void theRecipientLookupGivesOnlyTheName() {
    assertThat(ok(get(alice, "/v1/recipients/" + bob.username()))).isEqualTo(bob.person());
  }

  // --- Someone else's idempotency key ---

  @ParameterizedTest
  @MethodSource("postsWithAnId")
  void someoneElsesKeyDoesNotOpenTheirThings(String endpoint) {
    Deal deal = deal(alice, bob);
    ById target = WITH_ID.get(endpoint);
    Object id = target.id().apply(deal);
    User owner = target.allowed() == Allowed.OPERATOR ? newOperator() : bob;
    String key = newKey();
    HttpResponse<String> original = send(owner, endpoint, id, target.body(), key);
    ok(original);
    HttpResponse<String> missing = send(carol, endpoint, UUID.randomUUID(), target.body());
    List<?> before = ledger();

    assertSameAnswer(send(carol, endpoint, id, target.body(), key), missing);
    assertSameAnswer(send(owner, endpoint, id, target.body(), key), original);
    assertThat(ledger()).isEqualTo(before);
  }

  @ParameterizedTest
  @MethodSource("postsWithoutAnId")
  void someoneElsesKeyIsFreeForYourOwnRequests(String endpoint) {
    String body = WITHOUT_ID.get(endpoint).apply(carol);
    String key = newKey();
    HttpResponse<String> original = send(bob, endpoint, "", body, key);
    ok(original);
    List<?> aliceBefore = belongings(alice);
    List<?> bobBefore = belongings(bob);

    HttpResponse<String> answer = send(alice, endpoint, "", body, key);

    // A new payment of her own, and not Bob's result: that would have left her wallet as it was.
    for (String field : List.of("transferId", "holdId")) {
      if (ok(original).containsKey(field)) {
        assertThat(ok(answer).get(field)).isNotNull().isNotEqualTo(ok(original).get(field));
      }
    }
    assertThat(ok(answer)).containsEntry("amountMinor", 40);
    assertThat(belongings(alice)).isNotEqualTo(aliceBefore);
    assertThat(belongings(bob)).isEqualTo(bobBefore);
    assertSameAnswer(send(bob, endpoint, "", body, key), original);
  }

  // --- Helpers ---

  /** Refused exactly as for a missing id, down to the headers, and nothing in the ledger moved. */
  private void assertRefused(String endpoint, User intruder, Deal deal) {
    ById target = WITH_ID.get(endpoint);
    HttpResponse<String> missing = send(intruder, endpoint, UUID.randomUUID(), target.body());
    // Operators are found out by their role, before anything is looked up.
    assertThat(missing.statusCode()).isEqualTo(endpoint.equals(REVERSAL) ? 403 : 404);
    List<?> before = ledger();

    assertSameAnswer(send(intruder, endpoint, target.id().apply(deal), target.body()), missing);
    assertThat(ledger()).isEqualTo(before);
  }

  private void assertAllowed(String endpoint, Deal deal) {
    ById target = WITH_ID.get(endpoint);
    List<User> users =
        switch (target.allowed()) {
          case PAYER -> List.of(deal.payer());
          case PAYEE -> List.of(deal.payee());
          case BOTH_SIDES -> List.of(deal.payer(), deal.payee());
          case OPERATOR -> List.of(newOperator());
        };
    for (User user : users) {
      List<?> before = ledger();
      ok(send(user, endpoint, target.id().apply(deal), target.body()));
      if (endpoint.startsWith("POST")) {
        assertThat(ledger()).as("the comparison notices a change").isNotEqualTo(before);
      }
    }
  }

  private static void assertSameAnswer(HttpResponse<String> actual, HttpResponse<String> expected) {
    assertThat(actual.statusCode()).as(actual.body()).isEqualTo(expected.statusCode());
    assertThat(actual.body()).isEqualTo(expected.body());
    assertThat(comparableHeaders(actual)).isEqualTo(comparableHeaders(expected));
  }

  private static Map<String, List<String>> comparableHeaders(HttpResponse<String> response) {
    Map<String, List<String>> headers = new TreeMap<>(response.headers().map());
    headers.remove("date");
    headers.remove("connection"); // Tomcat closes each connection after its 100th request
    return headers;
  }

  private Deal deal(User payer, User payee) {
    Object transfer =
        ok(post(payer, "/v1/transfers", newKey(), payment(payee, 100))).get("transferId");
    String entry = latestEntry(payer);
    Object hold = ok(post(payer, "/v1/holds", newKey(), payment(payee, 100))).get("holdId");
    return new Deal(payer, payee, transfer.toString(), hold.toString(), entry);
  }

  private List<String> listedHolds(User user) {
    return JsonPath.read(get(user, "/v1/holds").body(), "$.items[*].holdId");
  }

  private HttpResponse<String> send(User user, String endpoint, Object id, String body) {
    return send(user, endpoint, id, body, newKey());
  }

  private HttpResponse<String> send(
      User user, String endpoint, Object id, String body, String key) {
    return send(request(user, endpoint, id, "", body).header(KEY, key));
  }

  /** {@code id} replaces whatever stands in braces in the endpoint's path. */
  private HttpRequest.Builder request(
      User user, String endpoint, Object id, String query, String body) {
    String path =
        endpoint.substring(endpoint.indexOf('/')).replaceFirst("\\{\\w+}", id.toString()) + query;
    return endpoint.startsWith("GET")
        ? request(path, user.token())
        : postRequest(user.token(), path, body);
  }

  /**
   * A fingerprint of every row that says who has what. Idempotency keys are left out: a refusal is
   * stored too, under the key of whoever was refused.
   */
  private List<?> ledger() {
    return Stream.of(
            "account_balances",
            "holds",
            "refunds",
            "journal_entries",
            "postings",
            "transfers",
            "transfer_fees")
        .map(table ->
            jdbc.sql("SELECT count(*), sum(hashtextextended(t::text, 0)) FROM " + table + " t")
                .query()
                .singleRow())
        .toList();
  }

  /** One user's balance, and how many postings, holds and stored results they have. */
  private List<?> belongings(User user) {
    return jdbc.sql(
            """
            SELECT b.balance_minor, b.held_minor,
                   (SELECT count(*) FROM postings WHERE account_id = b.account_id) AS postings,
                   (SELECT count(*) FROM holds
                     WHERE b.account_id IN (payer_account_id, payee_account_id)) AS holds,
                   (SELECT count(*) FROM idempotency_keys WHERE caller_id = :user) AS keys
              FROM account_balances b
             WHERE b.account_id = :account
            """)
        .param("user", user.id())
        .param("account", user.account())
        .query()
        .listOfRows();
  }
}
