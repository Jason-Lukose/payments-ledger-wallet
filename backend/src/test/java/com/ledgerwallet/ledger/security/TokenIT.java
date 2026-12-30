package com.ledgerwallet.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;

/**
 * Which tokens the API accepts. Every refused token is {@link #valid()} with one thing changed, and
 * {@link #theUnchangedTokenIsAccepted} proves that nothing else is wrong with it. {@link
 * KeycloakTokenIT} does the essentials with real tokens.
 */
class TokenIT extends ApiTestBase {

  private static final UUID USER = UUID.randomUUID();
  private static final String PATH = "/test/caller";

  @Value("${server.address}")
  String address;

  private static JWTClaimsSet.Builder valid() {
    return TestIssuer.claims(USER, "tess", "Tess Example");
  }

  @Test
  void theUnchangedTokenIsAccepted() {
    HttpResponse<String> response = get(PATH, TestIssuer.sign(valid()));

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
        .isEqualTo(
            Map.of(
                "id",
                USER.toString(),
                "username",
                "tess",
                "displayName",
                "Tess Example",
                "operator",
                false));
  }

  static Stream<Named<String>> refusedTokens() throws JOSEException {
    byte[] publicKey = TestIssuer.KEY.toRSAPublicKey().getEncoded();
    return Stream.of(
        named("not a token", "not-a-token"),
        named("expired", TestIssuer.sign(expiredFor(40))),
        named("never expires", TestIssuer.sign(valid().expirationTime(null))),
        named("not valid yet", TestIssuer.sign(valid().notBeforeTime(secondsFromNow(60)))),
        named("wrong issuer", TestIssuer.sign(valid().issuer("http://localhost:1/realms/ledger"))),
        named("wrong audience", TestIssuer.sign(valid().audience("another-api"))),
        named("no audience", TestIssuer.sign(valid().audience((String) null))),
        named(
            "another key with the same id",
            TestIssuer.sign(valid(), TestIssuer.newKey(TestIssuer.KEY.getKeyID()))),
        named("alg none", new PlainJWT(valid().build()).serialize()),
        named(
            "HS256 with the public key as the secret",
            TestIssuer.sign(
                valid(), JWSAlgorithm.HS256, TestIssuer.KEY.getKeyID(), new MACSigner(publicKey))),
        named(
            "right key, other algorithm",
            TestIssuer.sign(
                valid(),
                JWSAlgorithm.RS512,
                TestIssuer.KEY.getKeyID(),
                new RSASSASigner(TestIssuer.KEY))),
        named("ID token", TestIssuer.sign(valid().claim("typ", "ID"))),
        named("issued to another client", TestIssuer.sign(valid().claim("azp", "other-client"))),
        named("subject is not a UUID", TestIssuer.sign(valid().subject("tess"))),
        named("subject is a short UUID", TestIssuer.sign(valid().subject("1-1-1-1-1"))),
        named("no subject", TestIssuer.sign(valid().subject(null))),
        named("no username", TestIssuer.sign(valid().claim("preferred_username", null))));
  }

  @ParameterizedTest
  @MethodSource("refusedTokens")
  void aTokenWithOneDefectIsRefused(String token) {
    HttpResponse<String> response = get(PATH, token);

    assertUnauthenticated(response);
    assertThat(response.headers().firstValue("WWW-Authenticate"))
        .contains("Bearer error=\"invalid_token\"");
    assertThat(response.body()).doesNotContain(token);
  }

  @Test
  void aTokenJustPastItsExpiryIsStillAccepted() {
    assertThat(get(PATH, TestIssuer.sign(expiredFor(15))).statusCode()).isEqualTo(200);
  }

  // Unknown paths too, so nobody can find out which addresses exist without signing in. The last
  // three are pages that Spring would add by itself.
  @ParameterizedTest
  @ValueSource(
      strings = {
        PATH,
        "/",
        "/v1/me",
        "/v1/recipients/tess",
        "/v1/entries/test",
        "/no/such/path",
        "/error",
        "/login",
        "/logout",
        "/.well-known/oauth-protected-resource",
        "/.well-known/oauth-protected-resource/v1/me"
      })
  void withoutATokenEverythingIsRefused(String path) {
    HttpResponse<String> get = send(request(path));
    assertUnauthenticated(get);
    assertThat(get.headers().firstValue("WWW-Authenticate")).contains("Bearer");

    assertUnauthenticated(send(request(path).POST(BodyPublishers.noBody())));
  }

  @Test
  void aTokenOutsideTheAuthorizationHeaderIsIgnored() {
    assertUnauthenticated(send(request(PATH + "?access_token=" + TestIssuer.sign(valid()))));
  }

  @Test
  void passwordsAreNotAWayIn() {
    HttpResponse<String> response =
        send(request(PATH).header("Authorization", "Basic dXNlcjpwYXNzd29yZA=="));

    assertUnauthenticated(response);
    assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
  }

  @Test
  void nothingIsRememberedBetweenRequests() {
    HttpResponse<String> response = get(PATH, TestIssuer.sign(valid()));

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().map()).doesNotContainKey("set-cookie");
    assertUnauthenticated(send(request(PATH)));
  }

  @Test
  void otherWebsitesGetNoPermissionToReadResponses() {
    HttpResponse<String> response =
        send(request(PATH, TestIssuer.sign(valid())).header("Origin", "https://attacker.example"));

    assertThat(response.headers().map().keySet())
        .noneMatch(name -> name.startsWith("access-control-"));
  }

  @Test
  void onlyAnOperatorMayUseOperatorPaths() {
    assertThat(get("/v1/entries/test", TestIssuer.operatorToken()).statusCode()).isEqualTo(200);

    HttpResponse<String> refused = get("/v1/entries/test", TestIssuer.sign(valid()));
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(JsonPath.<String>read(refused.body(), "$.code")).isEqualTo("FORBIDDEN");
  }

  // Roles in other places or with other names, and a claim of the wrong shape.
  static Stream<JWTClaimsSet.Builder> notOperators() {
    return Stream.of(
        valid().claim("realm_access", Map.of("roles", List.of("OPERATOR", "admin"))),
        valid().claim("realm_access", Map.of("roles", "operator")),
        valid().claim("realm_access", "operator"),
        valid().claim("roles", List.of("operator")),
        valid().claim("scope", "operator ROLE_OPERATOR"),
        valid().claim("resource_access", Map.of("x", Map.of("roles", List.of("operator")))));
  }

  @ParameterizedTest
  @MethodSource("notOperators")
  void nothingElseMakesAnOperator(JWTClaimsSet.Builder claims) {
    assertThat(get("/v1/entries/test", TestIssuer.sign(claims)).statusCode()).isEqualTo(403);
  }

  /** The token names a key the application hasn't seen, so it must ask for the keys again. */
  @Test
  void whenTheKeysCannotBeFetchedTheTokenIsNotBlamed() {
    String token = TestIssuer.sign(valid(), TestIssuer.newKey("new-key"));
    TestIssuer.setDown(true);
    try {
      HttpResponse<String> response = get(PATH, token);
      assertThat(response.statusCode()).isEqualTo(503);
      assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("SIGN_IN_UNAVAILABLE");
    } finally {
      TestIssuer.setDown(false);
    }
    assertUnauthenticated(get(PATH, token));
  }

  @Test
  void onlyThisMachineCanConnect() {
    assertThat(address).isEqualTo("127.0.0.1");
  }

  private static JWTClaimsSet.Builder expiredFor(int seconds) {
    return valid()
        .issueTime(secondsFromNow(-300 - seconds))
        .expirationTime(secondsFromNow(-seconds));
  }

  private static Date secondsFromNow(int seconds) {
    return Date.from(Instant.now().plusSeconds(seconds));
  }

  private static void assertUnauthenticated(HttpResponse<String> response) {
    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
    assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("UNAUTHENTICATED");
  }
}
