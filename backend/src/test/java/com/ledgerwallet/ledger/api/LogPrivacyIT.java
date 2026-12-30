package com.ledgerwallet.ledger.api;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Sends real requests to every endpoint, with every kind of failure, and searches everything that
 * was logged for the values in them. The rule for log lines is in {@code application.yaml}.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogPrivacyIT extends RateLimitTestBase {

  private static final Logger LOG = LoggerFactory.getLogger(LogPrivacyIT.class);

  // Large and odd, so that it does not appear in a log by chance.
  private static final long CENTS = 7_351_964;

  private final LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());

  /** What must not be logged: a description, and the exact text. */
  private final Map<String, String> secrets = new LinkedHashMap<>();

  /** From the 5xx answers. Each must be in the log, which shows that the capture works. */
  private final List<String> errorIds = new ArrayList<>();

  @AfterEach
  void restoreLevels() {
    logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
    logging.setLogLevel("com.ledgerwallet", null);
    logging.setLogLevel("org.springframework.security", null);
  }

  @Test
  void nothingPrivateIsLoggedAtTheLevelsWeShip(CapturedOutput log) throws Exception {
    useEverything();

    assertThat(errorIds).hasSizeGreaterThan(10).allMatch(id -> log.getAll().contains(id));
    assertThat(leaks(log)).isEmpty();
  }

  /**
   * The root level at TRACE is what {@code LOGGING_LEVEL_ROOT=trace} does. The libraries that print
   * whole requests must stay quiet even then, because their own levels are set.
   */
  @Test
  void nothingPrivateIsLoggedWhileDebugging(CapturedOutput log) throws Exception {
    logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.TRACE);
    logging.setLogLevel("com.ledgerwallet", LogLevel.DEBUG);
    logging.setLogLevel("org.springframework.security", LogLevel.DEBUG);

    useEverything();

    // Spring Security was really logging, and about the caller.
    assertThat(log).contains("Set SecurityContextHolder to JwtAuthenticationToken");
    assertThat(errorIds).hasSizeGreaterThan(10).allMatch(id -> log.getAll().contains(id));
    assertThat(leaks(log)).isEmpty();
  }

  /** Without this, the tests above would also pass if the search or the capture were broken. */
  @Test
  void theSearchFindsWhatIsLogged(CapturedOutput log) throws Exception {
    useEverything();
    assertThat(secrets).hasSizeGreaterThan(20);

    secrets.values().forEach(secret -> LOG.info("a line with [{}] in it", secret));

    assertThat(leaks(log).keySet()).isEqualTo(secrets.keySet());
  }

  /** Each secret that was logged, with the first line that has it. */
  private Map<String, String> leaks(CapturedOutput log) {
    Map<String, String> found = new LinkedHashMap<>();
    List<String> lines = log.getAll().lines().toList();
    secrets.forEach((name, secret) ->
        lines.stream()
            .filter(line -> line.contains(secret))
            .findFirst()
            .ifPresent(line -> found.put(name, line)));
    return found;
  }

  private String secret(String name, String value) {
    secrets.put(name, value);
    return value;
  }

  /** A new value to put in a request, remembered as something that must not be logged. */
  private String marker(String name) {
    return secret(name, "marker" + UUID.randomUUID().toString().replace("-", ""));
  }

  private String key(String name) {
    return secret("key of " + name, newKey());
  }

  private String token(String name, String token) {
    // In parts as well, because a part of a token could be logged by itself.
    secret("claims in the token of " + name, token.split("\\.", -1)[1]);
    secret("signature of the token of " + name, token.split("\\.", -1)[2]);
    return token;
  }

  private User person(String name) {
    User user = newUser(name);
    token(name, user.token());
    secret("username of " + name, user.username());
    secret("display name of " + name, user.displayName());
    return user;
  }

  private void useEverything() throws Exception {
    secret("database password", APP_PASSWORD);
    secret("migration password", OWNER_PASSWORD);
    secret("an amount", Long.toString(CENTS));
    User payer = person("Zelda");
    User payee = person("Quentin");

    successes(payer, payee);
    // New people, because the ones above have used most of their allowance.
    everyEndpointWithUnknownIds(person("Ottoline"));
    badRequests(person("Barnaby"));
    badTokens(payer);
    failures(person("Philippa"));
    tooManyRequests(person("Leopold"), payee);
  }

  private void successes(User payer, User payee) throws SQLException {
    ok(post(payer, "/v1/deposits", key("deposit"), amount(5 * CENTS)));
    String transferKey = key("transfer");
    Map<String, Object> transfer =
        ok(post(payer, "/v1/transfers", transferKey, payment(payee, CENTS)));
    ok(post(payer, "/v1/transfers", transferKey, payment(payee, CENTS)));
    refused(
        post(payer, "/v1/transfers", transferKey, payment(payee, 1)),
        422,
        "IDEMPOTENCY_KEY_REUSED");
    refused(
        post(payee, "/v1/transfers", key("overdraft"), payment(payer, 9 * CENTS)),
        422,
        "INSUFFICIENT_FUNDS");
    String transferId = (String) transfer.get("transferId");
    ok(post(payee, "/v1/transfers/" + transferId + "/refunds", key("refund"), amount(CENTS)));
    ok(get(payer, "/v1/transfers/" + transferId));

    String held = holdFor(payer, payee, "hold to capture");
    ok(post(payee, "/v1/holds/" + held + "/capture", key("capture"), amount(CENTS)));
    ok(get(payee, "/v1/holds/" + held));
    String entry = latestEntry(payer);
    String released = holdFor(payer, payee, "hold to release");
    ok(post(payee, "/v1/holds/" + released + "/release", key("release"), null));

    String operator = token("the operator", TestIssuer.operatorToken());
    ok(
        send(
            postRequest(operator, "/v1/entries/" + entry + "/reversal", null)
                .header(KEY, key("reversal"))));

    ok(get("/v1/recipients/" + payee.username(), payer.token()));
    ok(get(payer, "/v1/accounts/" + payer.account()));
    ok(get(payer, "/v1/accounts/" + payer.account() + "/activity"));
  }

  private String holdFor(User payer, User payee, String name) {
    return (String) ok(post(payer, "/v1/holds", key(name), payment(payee, CENTS))).get("holdId");
  }

  /** Taken from the API document, so an endpoint added later is included. */
  private void everyEndpointWithUnknownIds(User user) throws IOException {
    Map<String, Map<String, Object>> paths =
        JsonPath.read(Files.readString(Path.of("openapi.json")), "$.paths");
    paths.forEach((path, methods) -> {
      String url =
          path.replace("{id}", UUID.randomUUID().toString())
              .replace("{username}", marker("unknown username"));
      if (methods.containsKey("get")) {
        get(url, user.token());
      }
      if (methods.containsKey("post")) {
        send(postRequest(user.token(), url, amount(CENTS)).header(KEY, key("post to " + path)));
      }
    });
  }

  private void badRequests(User user) throws IOException {
    for (String body :
        List.of(
            "{\"amountMinor\": " + marker("bare word in JSON") + "}",
            "{\"amountMinor\": \"" + marker("text for a number") + "\", \"currency\": \"USD\"}",
            "{\"amountMinor\": 1, \"currency\": \"" + marker("invalid currency") + "\"}",
            "{\"" + marker("unknown field") + "\": 1}",
            "{\"amountMinor\": 1, \"currency\": \"" + marker("unfinished JSON"))) {
      assertThat(post(user, "/v1/deposits", key("bad body"), body).statusCode()).isEqualTo(400);
    }
    String notAllowed = marker("invalid username") + "-";
    String payment =
        "{\"username\": \"%s\", \"amountMinor\": 1, \"currency\": \"USD\"}".formatted(notAllowed);
    refused(post(user, "/v1/holds", key("bad payee"), payment), 400, "VALIDATION_FAILED");

    String tooLong = key("a key that is too long").repeat(10);
    refused(post(user, "/v1/deposits", tooLong, amount(1)), 400, "VALIDATION_FAILED");
    refused(
        send(
            postRequest(user.token(), "/v1/deposits", amount(1))
                .header(KEY, key("the first of two"))
                .header(KEY, key("the second of two"))),
        400,
        "VALIDATION_FAILED");

    String account = "/v1/accounts/" + user.account();
    refused(get("/v1/accounts/" + marker("invalid id"), user.token()), 400, "MALFORMED_REQUEST");
    for (String query : List.of("limit=", "cursor=", "ignored=")) {
      get(user, account + "/activity?" + query + marker("query " + query));
    }
    assertThat(get("/v1/" + marker("unknown path"), user.token()).statusCode()).isEqualTo(404);
    assertThat(get("/v1/a%2F" + marker("suspicious path"), user.token()).statusCode())
        .isEqualTo(400);
    refused(
        send(
            request("/v1/deposits", user.token())
                .header(KEY, key("form"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString("a=" + marker("form field") + "%zz"))),
        400,
        "MALFORMED_REQUEST");

    // Spring would read a form in a PUT by itself, before it checks the token.
    refused(
        send(
            request("/v1/me")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .PUT(BodyPublishers.ofString("a=" + marker("form without a token") + "%zz"))),
        401,
        "UNAUTHENTICATED");

    // By hand, because Java's HTTP client refuses to send these.
    String post = "POST /v1/deposits HTTP/1.1\r\nHost: test\r\n";
    notHttp("GET /v1/" + marker("invalid path") + "|x HTTP/1.1\r\nHost: test\r\n");
    notHttp(
        "GET "
            + account
            + "/activity?cursor="
            + marker("query that cannot be decoded")
            + "%zz HTTP/1.1\r\nHost: test\r\nAuthorization: Bearer "
            + user.token()
            + "\r\n");
    notHttp("GET /v1/me HTTP/1.1\r\nHost: " + marker("invalid host") + "|x\r\n");
    notHttp(post + "Idempotency-Key: " + key("invalid header") + "\u0001\r\n");
    notHttp(post + "Authorization: Bearer " + marker("invalid token header") + "\u0001\r\n");
    notHttp(post + marker("header without colon") + "\r\n");
  }

  private void notHttp(String request) throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket.getOutputStream().write((request + "Connection: close\r\n\r\n").getBytes(UTF_8));
      assertThat(new String(socket.getInputStream().readAllBytes(), UTF_8))
          .startsWith("HTTP/1.1 400");
    }
  }

  private void badTokens(User user) {
    String forged =
        TestIssuer.sign(
            TestIssuer.claims(user.id(), user.username(), user.displayName()),
            TestIssuer.newKey(TestIssuer.KEY.getKeyID()));
    String expired =
        TestIssuer.sign(
            TestIssuer.claims(user.id(), user.username(), user.displayName())
                .expirationTime(Date.from(Instant.now().minusSeconds(600))));
    String header = user.token().split("\\.", -1)[0];
    for (String token :
        List.of(
            token("a forger", forged),
            token("long ago", expired),
            marker("token without dots"),
            header + "." + marker("claims that are not JSON") + ".c2ln",
            marker("token header") + ".e30.c2ln",
            marker("token with odd characters") + "!")) {
      refused(get("/v1/me", token), 401, "UNAUTHENTICATED");
    }
  }

  private void failures(User user) throws SQLException {
    for (String kind :
        List.of(
            "bug",
            "bad-sql",
            "conflict",
            "deadlock",
            "broken-ledger-rule",
            "hold-just-expired",
            "connection-lost",
            "shutdown",
            "no-connection",
            "no-transaction")) {
      failed(get("/test/failures/" + kind, user.token()));
    }
    refused(get("/test/failures/in-progress", user.token()), 409, "REQUEST_IN_PROGRESS");

    // Someone else who was given the same username. The database refuses the row.
    String twin =
        token("the twin", TestIssuer.token(UUID.randomUUID(), user.username(), "Philippa Twin"));
    secret("display name of the twin", "Philippa Twin");
    refused(get("/v1/me", twin), 409, "USERNAME_TAKEN");

    // Statements that have a key, a username or a name in them, and fail.
    String key = key("a deposit that failed");
    withoutPermission(
        "UPDATE ON idempotency_keys", () -> failed(post(user, "/v1/deposits", key, amount(CENTS))));
    String stranger =
        token("a stranger", TestIssuer.token(UUID.randomUUID(), "stranger_9x7", "Una Known"));
    secret("username of a stranger", "stranger_9x7");
    secret("display name of a stranger", "Una Known");
    withoutPermission("INSERT ON profiles", () -> failed(get("/v1/me", stranger)));
    withoutPermission(
        "SELECT ON profiles",
        () -> failed(get("/v1/recipients/" + marker("username in a failed lookup"), user.token())));
  }

  private void failed(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isGreaterThanOrEqualTo(500);
    errorIds.add(JsonPath.read(response.body(), "$.errorId"));
  }

  private static void withoutPermission(String permission, Runnable action) throws SQLException {
    try (Connection owner = ownerConnection();
        var statement = owner.createStatement()) {
      statement.execute("REVOKE " + permission + " FROM ledger_app");
      try {
        action.run();
      } finally {
        statement.execute("GRANT " + permission + " TO ledger_app");
      }
    }
  }

  private void tooManyRequests(User user, User payee) {
    HttpResponse<String> last = null;
    for (int i = 0; i <= MONEY_BURST; i++) {
      last = post(user, "/v1/transfers", key("transfer " + i), payment(payee, CENTS));
    }
    refused(last, 429, "TOO_MANY_REQUESTS");
    for (int i = 0; i <= LOOKUP_BURST; i++) {
      last = get("/v1/recipients/" + payee.username(), user.token());
    }
    refused(last, 429, "TOO_MANY_REQUESTS");
  }
}
