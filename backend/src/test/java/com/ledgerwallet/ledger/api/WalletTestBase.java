package com.ledgerwallet.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * People with wallets who use the API over HTTP. Two things are checked on every response, in every
 * test: it never contains someone else's account id, and {@code openapi.json} mentions its error.
 */
abstract class WalletTestBase extends ApiTestBase {

  private static final String OPEN_API = read(Path.of("openapi.json"));

  @Autowired JdbcClient jdbc;

  // Several threads send requests in some tests.
  private final List<User> users = new CopyOnWriteArrayList<>();

  record User(UUID id, String username, String displayName, UUID account, String token) {

    Map<String, String> person() {
      return Map.of("username", username, "displayName", displayName);
    }
  }

  private interface TokenMaker {
    String token(UUID id, String username, String displayName);
  }

  User newUser(String name) {
    return signUp(name, TestIssuer::token);
  }

  /** An operator is also a user, with a wallet of their own. */
  User newOperator() {
    return signUp("Operator", TestIssuer::operatorToken);
  }

  private User signUp(String name, TokenMaker maker) {
    UUID id = UUID.randomUUID();
    String username =
        name.toLowerCase(Locale.ROOT) + "_" + id.toString().replace("-", "").substring(0, 16);
    String token = maker.token(id, username, name + " Example");
    HttpResponse<String> me = get("/v1/me", token);
    assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
    UUID account = UUID.fromString(JsonPath.read(me.body(), "$.accountId"));
    User user = new User(id, username, name + " Example", account, token);
    users.add(user);
    return user;
  }

  User newUser(String name, long cents) {
    User user = newUser(name);
    ok(post(user, "/v1/deposits", newKey(), amount(cents)));
    return user;
  }

  static String newKey() {
    return UUID.randomUUID().toString();
  }

  static String amount(long cents) {
    return "{\"amountMinor\": %d, \"currency\": \"USD\"}".formatted(cents);
  }

  static String payment(User to, long cents) {
    return "{\"username\": \"%s\", \"amountMinor\": %d, \"currency\": \"USD\"}"
        .formatted(to.username(), cents);
  }

  /** {@code body} may be null, for the endpoints that take none. */
  HttpResponse<String> post(User user, String path, String key, String body) {
    return checked(user, send(postRequest(user.token(), path, body).header(KEY, key)));
  }

  static final String KEY = "Idempotency-Key";

  HttpRequest.Builder postRequest(String token, String path, String body) {
    HttpRequest.Builder request = request(path, token);
    return body == null
        ? request.POST(BodyPublishers.noBody())
        : request.header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
  }

  HttpResponse<String> get(User user, String path) {
    return checked(user, get(path, user.token()));
  }

  private HttpResponse<String> checked(User receiver, HttpResponse<String> response) {
    for (User other : users) {
      if (!other.equals(receiver)) {
        assertThat(response.body()).doesNotContain(other.account().toString());
      }
    }
    if (response.statusCode() >= 400) {
      assertDocumented(response);
    }
    return response;
  }

  private static void assertDocumented(HttpResponse<String> response) {
    String path = response.request().uri().getPath().replaceAll("[0-9a-f-]{36}", "{id}");
    String method = response.request().method().toLowerCase(Locale.ROOT);
    Map<String, Map<String, Object>> documented =
        JsonPath.read(OPEN_API, "$.paths['%s'].%s.responses".formatted(path, method));
    String status = Integer.toString(response.statusCode());
    assertThat(documented).as("%s %s", method, path).containsKey(status);
    assertThat(documented.get(status).get("description").toString().split(", "))
        .as("errors of %s %s in openapi.json", method, path)
        .contains(code(response));
  }

  static Map<String, Object> ok(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JsonPath.read(response.body(), "$");
  }

  static void refused(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
    assertThat(code(response)).isEqualTo(code);
  }

  static String code(HttpResponse<String> response) {
    return JsonPath.read(response.body(), "$.code");
  }

  /** Posted, pending and available, in cents. */
  void assertBalance(User user, long posted, long pending) {
    Map<String, Object> balance = ok(get(user, "/v1/accounts/" + user.account()));
    assertThat(balance)
        .containsOnlyKeys("accountId", "postedMinor", "pendingMinor", "availableMinor", "currency")
        .containsEntry("accountId", user.account().toString())
        .containsEntry("currency", "USD");
    assertThat(
            List.of(
                number(balance, "postedMinor"),
                number(balance, "pendingMinor"),
                number(balance, "availableMinor")))
        .isEqualTo(List.of(posted, pending, posted - pending));
  }

  /** The JSON library returns an Integer or a Long, depending on the size. */
  static long number(Map<String, Object> body, String field) {
    return ((Number) body.get(field)).longValue();
  }

  /** The newest entry in this user's history, as an operator would be told it. */
  String latestEntry(User user) {
    return JsonPath.read(
        get(user, "/v1/accounts/" + user.account() + "/activity?limit=1").body(),
        "$.items[0].entryId");
  }

  /**
   * A hold whose deadline passed an hour ago, which the expiry job has not seen. Written by the
   * schema owner, because the application cannot backdate one.
   */
  UUID overdueHold(User payer, User payee, long cents) throws SQLException {
    UUID hold = UUID.randomUUID();
    try (Connection owner = ownerConnection()) {
      owner.setAutoCommit(false);
      try (var insert =
              owner.prepareStatement(
                  """
                  INSERT INTO holds (id, payer_account_id, payee_account_id, amount_minor, currency,
                                     created_at, expires_at)
                  VALUES (?, ?, ?, ?, 'USD', now() - interval '1 day', now() - interval '1 hour')
                  """);
          var reserve =
              owner.prepareStatement(
                  "UPDATE account_balances SET held_minor = held_minor + ? WHERE account_id = ?")) {
        insert.setObject(1, hold);
        insert.setObject(2, payer.account());
        insert.setObject(3, payee.account());
        insert.setLong(4, cents);
        insert.executeUpdate();
        reserve.setLong(1, cents);
        reserve.setObject(2, payer.account());
        reserve.executeUpdate();
      }
      owner.commit();
    }
    return hold;
  }

  static Connection ownerConnection() throws SQLException {
    return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ledger_owner", OWNER_PASSWORD);
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
