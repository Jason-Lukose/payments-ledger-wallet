package com.ledgerwallet.ledger.demo;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.DemoUser;
import com.ledgerwallet.ledger.support.WalletSignIn;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The story behind {@code make demo}, told to the API that {@code make run} started. It only knows
 * what a real client knows: two addresses, and the names and passwords of three people.
 *
 * <p>Every step checks its own result, and the first surprise ends the demo with an error. So it
 * cannot print a happy ending that did not happen.
 *
 * <p>The database may hold the money of earlier runs. That is why all checks are about how much a
 * balance has changed since the start.
 */
final class HttpDemo {

  /** What went wrong, in words for the person who ran the demo. */
  private static final class DemoFailed extends RuntimeException {
    private static final long serialVersionUID = 1L;

    DemoFailed(String problem) {
      super(problem);
    }
  }

  private record Balance(long posted, long held) {}

  private record Answer(int status, String body) {
    <T> T read(String path) {
      return JsonPath.read(body, path);
    }

    long number(String path) {
      return this.<Number>read(path).longValue();
    }
  }

  /** Someone who has signed in. Not a record, whose toString would show the token. */
  private final class User {
    private final String token;
    private final String account;
    private final Balance start;

    User(DemoUser who) {
      this.token = signIn(who);
      // The first visit creates the wallet.
      this.account = ok(get("/v1/me")).read("$.accountId");
      this.start = balance();
    }

    Answer get(String path) {
      return send(request(path, token).GET());
    }

    Answer post(String path, String key, String json) {
      return send(
          request(path, token)
              .header("Idempotency-Key", key)
              .header("Content-Type", "application/json")
              .POST(BodyPublishers.ofString(json)));
    }

    Balance change() {
      Balance now = balance();
      return new Balance(now.posted() - start.posted(), now.held() - start.held());
    }

    Balance balance() {
      Answer answer = ok(get("/v1/accounts/" + account));
      return new Balance(answer.number("$.postedMinor"), answer.number("$.pendingMinor"));
    }
  }

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final String api = "http://127.0.0.1:" + setting("LEDGER_API_PORT");
  private final String keycloak = "http://localhost:" + setting("KEYCLOAK_PORT");

  public static void main(String[] args) {
    try {
      new HttpDemo().run();
    } catch (DemoFailed e) {
      System.out.println();
      System.out.println("DEMO FAILED: " + e.getMessage());
      System.exit(1);
    }
  }

  private void run() {
    Answer withoutToken = send(request("/v1/me", null).GET());
    check(withoutToken.status() == 401, "a request without a token was not refused with 401");

    User alice = new User(DemoUser.ALICE);
    User bob = new User(DemoUser.BOB);
    User olivia = new User(DemoUser.OLIVIA);

    say("Test money, in US cents. The columns show the change since this demo began.");
    say("\"Held\" is the part of Alice's money that is reserved.");
    say("");
    say("%-52s %8s %8s %8s".formatted("", "Alice", "held", "Bob"));
    show("Alice, Bob and Olivia sign in through Keycloak", alice, 0, 0, bob, 0);

    ok(alice.post("/v1/deposits", newKey(), usd(10_000)));
    show("Alice deposits 10000", alice, 10_000, 0, bob, 0);

    String key = newKey();
    Answer first = ok(alice.post("/v1/transfers", key, usdToBob(2_500)));
    String transfer = first.read("$.transferId");
    show("Alice sends Bob 2500", alice, 7_500, 0, bob, 2_500);

    Answer second = ok(alice.post("/v1/transfers", key, usdToBob(2_500)));
    show("The same request arrives again, with the same key", alice, 7_500, 0, bob, 2_500);
    check(second.equals(first), "the repeated request got a different answer");
    say("    Both answers name transfer " + transfer + ".");

    String hold = ok(alice.post("/v1/holds", newKey(), usdToBob(3_000))).read("$.holdId");
    show("Alice reserves 3000 for Bob", alice, 7_500, 3_000, bob, 2_500);

    ok(bob.post("/v1/holds/" + hold + "/capture", newKey(), usd(2_000)));
    show("Bob takes 2000 of it, and the rest is released", alice, 5_500, 0, bob, 4_500);

    ok(bob.post("/v1/transfers/" + transfer + "/refunds", newKey(), usd(500)));
    show("Bob refunds 500 of the transfer", alice, 6_000, 0, bob, 4_000);

    say("");
    say("Alice reads her activity, newest first:");
    Answer activity = ok(alice.get("/v1/accounts/" + alice.account + "/activity?limit=4"));
    List<Map<String, Object>> items = activity.read("$.items");
    List<String> lines =
        items.stream()
            .map(i ->
                "%-8s %+6d".formatted(i.get("type"), ((Number) i.get("amountMinor")).longValue()))
            .toList();
    lines.forEach(line -> say("    " + line));
    check(
        lines.equals(
            List.of("REFUND     +500", "CAPTURE   -2000", "TRANSFER  -2500", "DEPOSIT  +10000")),
        "Alice's activity does not match what happened");

    say("");
    Answer notBobs = bob.get("/v1/accounts/" + alice.account);
    Answer noSuchAccount = bob.get("/v1/accounts/" + UUID.randomUUID());
    check(notBobs.status() == 404, "Bob was not refused Alice's account");
    check(notBobs.equals(noSuchAccount), "the refusal gives away that Alice's account exists");
    say("Bob asks for Alice's account:       404, the same as for one that doesn't exist");

    String reversal = "/v1/entries/" + activity.<String>read("$.items[1].entryId") + "/reversal";
    Answer notAnOperator = alice.post(reversal, newKey(), "");
    check(notAnOperator.status() == 403, "Alice was not refused the reversal");
    say("Alice tries to reverse the capture: 403, only an operator may");
    say("");
    show("Neither attempt moved money", alice, 6_000, 0, bob, 4_000);

    ok(olivia.post(reversal, newKey(), ""));
    show("Olivia, an operator, reverses the capture", alice, 8_000, 0, bob, 2_000);

    say("");
    say(
        "Balances now: Alice %d, Bob %d. Every step was checked."
            .formatted(alice.balance().posted(), bob.balance().posted()));
  }

  /** Prints the step with the balances the API reports, after checking that they are right. */
  private static void show(
      String step, User alice, long alicePosted, long aliceHeld, User bob, long bobPosted) {
    Balance a = alice.change();
    Balance b = bob.change();
    say("%-52s %+8d %8d %+8d".formatted(step, a.posted(), a.held(), b.posted()));
    check(
        a.equals(new Balance(alicePosted, aliceHeld)) && b.equals(new Balance(bobPosted, 0)),
        "this step should give Alice %+d, held %d, and Bob %+d"
            .formatted(alicePosted, aliceHeld, bobPosted));
  }

  private String signIn(DemoUser who) {
    try {
      return new WalletSignIn(keycloak + "/realms/ledger")
          .signIn(who.username(), setting(who.passwordVariable()))
          .accessToken();
    } catch (UncheckedIOException e) {
      throw nothingAnswers("Keycloak", keycloak);
    } catch (IllegalStateException e) {
      throw new DemoFailed(who.username() + " could not sign in: " + e.getMessage());
    }
  }

  private HttpRequest.Builder request(String path, String token) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(api + path)).timeout(Duration.ofSeconds(30));
    return token == null ? request : request.header("Authorization", "Bearer " + token);
  }

  /**
   * Waits as long as the API asks when the user has sent too many requests, as after several demos
   * in a row. A refused request moved nothing, so sending it again is safe.
   */
  private Answer send(HttpRequest.Builder builder) {
    HttpRequest request = builder.build();
    try {
      HttpResponse<String> response = http.send(request, BodyHandlers.ofString());
      for (int tries = 1; response.statusCode() == 429 && tries < 5; tries++) {
        long seconds = response.headers().firstValueAsLong("Retry-After").orElse(1);
        say("    (rate limit: waiting " + seconds + " s, as the API asks)");
        Thread.sleep(Duration.ofSeconds(seconds));
        response = http.send(request, BodyHandlers.ofString());
      }
      return new Answer(response.statusCode(), response.body());
    } catch (IOException e) {
      throw nothingAnswers("The API", api);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new DemoFailed("interrupted");
    }
  }

  private static DemoFailed nothingAnswers(String what, String address) {
    return new DemoFailed(
        what + " does not answer at " + address + ". Start it with make run, in another terminal.");
  }

  /**
   * The step that failed is the one after the last line printed. Errors name no person or amount.
   */
  private static Answer ok(Answer answer) {
    check(
        answer.status() == 200,
        "the next step was answered with " + answer.status() + ": " + answer.body());
    return answer;
  }

  private static void check(boolean condition, String problem) {
    if (!condition) {
      throw new DemoFailed(problem);
    }
  }

  private static String setting(String name) {
    String value = System.getenv(name);
    check(value != null, name + " is not set. Run this with make demo, which reads .env.");
    return value;
  }

  private static String usd(long cents) {
    return "{\"amountMinor\": %d, \"currency\": \"USD\"}".formatted(cents);
  }

  private static String usdToBob(long cents) {
    return "{\"username\": \"bob\", \"amountMinor\": %d, \"currency\": \"USD\"}".formatted(cents);
  }

  private static String newKey() {
    return UUID.randomUUID().toString();
  }

  private static void say(String line) {
    System.out.println(line);
  }
}
