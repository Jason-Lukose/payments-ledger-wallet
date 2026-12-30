package com.ledgerwallet.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.HttpTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The application starts with nothing listening at Keycloak's address. */
class KeycloakDownIT extends HttpTestBase {

  private static final String NOBODY_THERE = "http://localhost:1/realms/ledger";

  @DynamicPropertySource
  static void unreachableIssuer(DynamicPropertyRegistry registry) {
    registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> NOBODY_THERE);
  }

  @Test
  void itStartsAndSaysThatSignInIsUnavailable() {
    String token =
        TestIssuer.sign(
            TestIssuer.claims(UUID.randomUUID(), "tess", "Tess Example").issuer(NOBODY_THERE));

    HttpResponse<String> response = get("/v1/me", token);

    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
    assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("SIGN_IN_UNAVAILABLE");
    assertThat(response.body()).doesNotContain("localhost", token);
    // Without a token there is nothing to check, so the answer is the usual one.
    assertThat(send(request("/v1/me")).statusCode()).isEqualTo(401);
  }
}
