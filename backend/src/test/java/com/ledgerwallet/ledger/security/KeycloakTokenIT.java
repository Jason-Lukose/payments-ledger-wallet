package com.ledgerwallet.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.support.DemoUser;
import com.ledgerwallet.ledger.support.HttpTestBase;
import com.ledgerwallet.ledger.support.TestKeycloak;
import com.ledgerwallet.ledger.support.WalletSignIn;
import com.ledgerwallet.ledger.support.WalletSignIn.Pkce;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The application trusting a real Keycloak, set up from the project's realm file. */
class KeycloakTokenIT extends HttpTestBase {

  @DynamicPropertySource
  static void realIssuer(DynamicPropertyRegistry registry) {
    registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", TestKeycloak::issuer);
  }

  @ParameterizedTest
  @EnumSource(DemoUser.class)
  void aRealTokenIdentifiesTheCaller(DemoUser user) {
    String token = TestKeycloak.signIn(user).accessToken();
    boolean operator = user == DemoUser.OLIVIA;

    HttpResponse<String> response = get("/test/caller", token);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
        .isEqualTo(
            Map.of(
                "id", user.id().toString(),
                "username", user.username(),
                "displayName", user.displayName(),
                "operator", operator));
    assertThat(get("/v1/entries/test", token).statusCode()).isEqualTo(operator ? 200 : 403);
  }

  @Test
  void aRealTokenThatWasChangedIsRefused() {
    String token = TestKeycloak.signIn(DemoUser.ALICE).accessToken();
    String olivia = TestKeycloak.signIn(DemoUser.OLIVIA).accessToken();
    // Olivia's signed claims with Alice's signature: both halves are real.
    String mixed =
        olivia.substring(0, olivia.lastIndexOf('.') + 1)
            + token.substring(token.lastIndexOf('.') + 1);

    assertThat(get("/test/caller", token).statusCode()).isEqualTo(200);
    assertThat(get("/test/caller", olivia).statusCode()).isEqualTo(200);
    assertThat(get("/test/caller", mixed).statusCode()).isEqualTo(401);
  }

  @Test
  void theOtherTokensFromASignInAreRefused() {
    WalletSignIn wallet = new WalletSignIn(TestKeycloak.issuer());
    Pkce pkce = Pkce.create();
    String code =
        wallet.authorize(pkce, DemoUser.BOB.username(), TestKeycloak.password(DemoUser.BOB));
    Map<String, Object> tokens = wallet.exchange(code, pkce.verifier()).body();

    assertThat(get("/test/caller", (String) tokens.get("access_token")).statusCode())
        .isEqualTo(200);
    assertThat(get("/test/caller", (String) tokens.get("id_token")).statusCode()).isEqualTo(401);
    assertThat(get("/test/caller", (String) tokens.get("refresh_token")).statusCode())
        .isEqualTo(401);
  }
}
