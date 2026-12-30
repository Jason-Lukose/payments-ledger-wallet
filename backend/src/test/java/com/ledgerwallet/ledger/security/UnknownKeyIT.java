package com.ledgerwallet.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Tokens that name a signing key nobody has heard of. Anyone can make them without signing in. */
@ExtendWith(OutputCaptureExtension.class)
class UnknownKeyIT extends ApiTestBase {

  private static final int REQUESTS = 50;
  // Two in ten seconds are allowed. This leaves room for a machine that needs 40 seconds.
  private static final int FEW = 10;

  private static final RSAKey ATTACKERS_KEY = TestIssuer.newKey("attacker");

  @Test
  void theyHardlyEverMakeUsAskKeycloak() throws JOSEException {
    String good = goodToken(TestIssuer.KEY);
    assertThat(get("/test/caller", good).statusCode()).isEqualTo(200);
    int before = TestIssuer.fetches();

    for (int i = 0; i < REQUESTS; i++) {
      assertRefused(get("/test/caller", tokenWithUnknownKey()));
    }

    assertThat(TestIssuer.fetches() - before).isLessThan(FEW);
    assertThat(get("/test/caller", good).statusCode()).isEqualTo(200);
  }

  @Test
  void theyCannotFillTheLogWhileKeycloakIsFailing(CapturedOutput log) throws JOSEException {
    int before = log.getAll().length();
    TestIssuer.setDown(true);
    try {
      for (int i = 0; i < REQUESTS; i++) {
        HttpResponse<String> response = get("/test/caller", tokenWithUnknownKey());
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(code(response)).isEqualTo("SIGN_IN_UNAVAILABLE");
        // An error id always leads to a line in the log.
        if (response.body().contains("errorId")) {
          assertThat(log).contains("error id " + JsonPath.read(response.body(), "$.errorId"));
        }
      }
    } finally {
      TestIssuer.setDown(false);
    }
    String logged = log.getAll().substring(before);
    assertThat(logged.lines().count()).as(logged).isLessThan(FEW);
    assertThat(logged).doesNotContain("\tat ");
  }

  /** When Keycloak really has a new key, users wait seconds for it, even during such an attack. */
  @Test
  void aNewKeyIsStillPickedUp() throws Exception {
    for (int i = 0; i < 5; i++) {
      get("/test/caller", tokenWithUnknownKey());
    }
    RSAKey newKey = TestIssuer.newKey(UUID.randomUUID().toString());
    TestIssuer.publish(newKey);
    String token = goodToken(newKey);

    long start = System.nanoTime();
    awaitStatus(200, token);
    System.out.printf("A new key was accepted after %d s%n", secondsSince(start));
    // And with the keys just fetched, a key that isn't among them is the token's fault.
    awaitStatus(401, tokenWithUnknownKey());
  }

  /** Until then the only other answer is "try again". A 401 would make the app drop the token. */
  private void awaitStatus(int expected, String token) throws InterruptedException {
    long start = System.nanoTime();
    HttpResponse<String> response = get("/test/caller", token);
    while (response.statusCode() != expected && secondsSince(start) < 60) {
      assertThat(code(response)).isEqualTo("SIGN_IN_UNAVAILABLE");
      Thread.sleep(200); // only paces the polling
      response = get("/test/caller", token);
    }
    assertThat(response.statusCode()).isEqualTo(expected);
  }

  private static String goodToken(RSAKey key) {
    return TestIssuer.sign(TestIssuer.claims(UUID.randomUUID(), "tess", "Tess Example"), key);
  }

  private static String tokenWithUnknownKey() throws JOSEException {
    return TestIssuer.sign(
        TestIssuer.claims(UUID.randomUUID(), "tess", "Tess Example"),
        JWSAlgorithm.RS256,
        UUID.randomUUID().toString(),
        new RSASSASigner(ATTACKERS_KEY));
  }

  /** 401 if Keycloak was asked and doesn't have the key, 503 if it was not asked. */
  private static void assertRefused(HttpResponse<String> response) {
    assertThat(response.statusCode() + " " + code(response))
        .isIn("401 UNAUTHENTICATED", "503 SIGN_IN_UNAVAILABLE");
  }

  private static String code(HttpResponse<String> response) {
    return JsonPath.read(response.body(), "$.code");
  }

  private static long secondsSince(long start) {
    return Duration.ofNanos(System.nanoTime() - start).toSeconds();
  }
}
