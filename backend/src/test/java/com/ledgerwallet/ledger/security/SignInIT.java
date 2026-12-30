package com.ledgerwallet.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.ledgerwallet.ledger.support.DemoUser;
import com.ledgerwallet.ledger.support.TestKeycloak;
import com.ledgerwallet.ledger.support.WalletSignIn;
import com.ledgerwallet.ledger.support.WalletSignIn.Page;
import com.ledgerwallet.ledger.support.WalletSignIn.Pkce;
import com.ledgerwallet.ledger.support.WalletSignIn.TokenResponse;
import com.ledgerwallet.ledger.support.WalletSignIn.Tokens;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Proves the settings in {@code keycloak/ledger-realm.json} against a real Keycloak. */
class SignInIT {

  /** The login itself still exists, but the app is no longer part of it. */
  private static final String APP_SIGNED_OUT = "Session doesn't have required client";

  private final WalletSignIn wallet = new WalletSignIn(TestKeycloak.issuer());

  @ParameterizedTest
  @EnumSource(DemoUser.class)
  void aSignInReturnsAShortLivedTokenForThisApiOnly(DemoUser user) {
    Tokens tokens = TestKeycloak.signIn(user);
    Map<String, Object> claims = tokens.accessTokenClaims();

    assertThat(claims)
        .containsEntry("iss", TestKeycloak.issuer())
        .containsEntry("aud", "ledger-api")
        .containsEntry("azp", "ledger-wallet")
        .containsEntry("typ", "Bearer")
        .containsEntry("sub", user.id().toString())
        .containsEntry("preferred_username", user.username())
        .containsEntry("name", user.displayName());
    assertThat(number(claims, "exp") - number(claims, "iat")).isEqualTo(300);
    assertThat(tokens.expiresInSeconds()).isEqualTo(300);
  }

  @Test
  void onlyOliviaIsAnOperator() {
    assertThat(TestKeycloak.signIn(DemoUser.OLIVIA).accessTokenClaims())
        .containsEntry("realm_access", Map.of("roles", List.of("operator")));
    assertThat(TestKeycloak.signIn(DemoUser.ALICE).accessTokenClaims())
        .doesNotContainKeys("realm_access", "resource_access");
    assertThat(TestKeycloak.signIn(DemoUser.BOB).accessTokenClaims())
        .doesNotContainKeys("realm_access", "resource_access");
  }

  /** The demo users do have an email address, so this would notice one being added to the token. */
  @Test
  void theTokenHoldsNoOtherPersonalData() {
    Map<String, Object> claims = TestKeycloak.signIn(DemoUser.ALICE).accessTokenClaims();

    assertThat(claims)
        .doesNotContainKeys("email", "email_verified", "given_name", "family_name", "locale");
    assertThat(claims.toString()).doesNotContain("@");
  }

  @Test
  void theAppCannotAskForMoreThanTheTokenAllows() {
    for (String scope : List.of("openid email", "openid profile", "openid offline_access")) {
      Map<String, String> request = WalletSignIn.authorizationRequest(Pkce.create());
      request.put("scope", scope);

      assertThat(wallet.open(request).callbackParameters())
          .as(scope)
          .containsEntry("error", "invalid_scope")
          .doesNotContainKey("code");
    }
  }

  @Test
  void aSignInWithoutPkceIsRefused() {
    Map<String, String> request = WalletSignIn.authorizationRequest(Pkce.create());
    request.remove("code_challenge");
    request.remove("code_challenge_method");

    assertThat(wallet.open(request).callbackParameters())
        .containsEntry("error", "invalid_request")
        .containsEntry("error_description", "Missing parameter: code_challenge_method")
        .doesNotContainKey("code");
  }

  @Test
  void theWeakPlainPkceMethodIsRefused() {
    Pkce pkce = Pkce.create();
    Map<String, String> request = WalletSignIn.authorizationRequest(pkce);
    request.put("code_challenge", pkce.verifier());
    request.put("code_challenge_method", "plain");

    assertThat(wallet.open(request).callbackParameters())
        .containsEntry("error", "invalid_request")
        .containsEntry(
            "error_description",
            "Invalid parameter: code challenge method is not matching the configured one")
        .doesNotContainKey("code");
  }

  @Test
  void theImplicitFlowIsRefused() {
    Map<String, String> request = WalletSignIn.authorizationRequest(Pkce.create());
    request.put("response_type", "token");

    Page page = wallet.open(request);
    assertThat(page.location()).startsWith(WalletSignIn.REDIRECT_URI + "#");
    assertThat(page.location()).contains("error=unauthorized_client").doesNotContain("token=");
  }

  @Test
  void aCodeIsUselessWithoutItsVerifier() {
    String code = authorizeAlice(Pkce.create());

    assertRefused(
        wallet.exchange(code, Pkce.create().verifier()),
        "invalid_grant",
        "PKCE verification failed: Code mismatch");
  }

  @Test
  void aCodeWorksOnce() {
    Pkce pkce = Pkce.create();
    String code = authorizeAlice(pkce);
    Tokens first = wallet.exchange(code, pkce.verifier()).tokens();

    assertRefused(wallet.exchange(code, pkce.verifier()), "invalid_grant", "Code not valid");
    // A code seen twice may have been stolen, so Keycloak also cancels the tokens it gave out.
    assertRefused(wallet.refresh(first.refreshToken()), "invalid_grant", APP_SIGNED_OUT);
  }

  @Test
  void aPasswordCannotBeSwappedForATokenDirectly() {
    assertRefused(
        passwordGrant(WalletSignIn.CLIENT_ID),
        "unauthorized_client",
        "Client not allowed for direct access grants");
  }

  /** Keycloak adds this client to every realm, with password sign-in allowed. */
  @Test
  void theBuiltInCommandLineClientIsNoWayAroundThat() {
    assertRefused(
        passwordGrant("admin-cli"),
        "invalid_client",
        "Invalid client or Invalid client credentials");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://attacker.example/callback",
        "com.ledgerwallet.app:/oauth/callback/other",
        "http://127.0.0.1:58091/callback",
        "http://localhost:58090/callback"
      })
  void anUnlistedRedirectUriIsRefusedWithoutRedirecting(String redirectUri) {
    Map<String, String> request = WalletSignIn.authorizationRequest(Pkce.create());
    request.put("redirect_uri", redirectUri);

    Page page = wallet.open(request);
    assertThat(page.status()).isEqualTo(400);
    assertThat(page.location()).isNull();
    assertThat(page.body()).contains("Invalid parameter: redirect_uri");
  }

  // Otherwise a user could change the display name that senders check before paying.
  @ParameterizedTest
  @ValueSource(strings = {"account", "account-console"})
  void theBuiltInAccountPagesAreOff(String client) {
    Map<String, String> request = WalletSignIn.authorizationRequest(Pkce.create());
    request.put("client_id", client);
    request.put("redirect_uri", TestKeycloak.issuer() + "/account/");

    Page page = wallet.open(request);

    assertThat(page.status()).isEqualTo(400);
    assertThat(page.body()).contains("Client disabled");
  }

  @Test
  void aWrongPasswordIsRefused() {
    Page loginPage = wallet.open(WalletSignIn.authorizationRequest(Pkce.create()));

    Page result = wallet.submitLogin(loginPage, DemoUser.BOB.username(), "not-the-password");
    assertThat(result.status()).isEqualTo(200);
    assertThat(result.location()).isNull();
    assertThat(result.body()).contains("Invalid username or password.");
  }

  /**
   * Anyone who knows a username can type wrong passwords for it. A couple of quick ones must not
   * lock the owner out, but many must, or the password could be guessed.
   */
  @Test
  void onlyManyWrongPasswordsLockTheRightOneOut() {
    enterPasswordForLockedOutUser("wrong");
    enterPasswordForLockedOutUser("wrong");
    assertThat(enterPasswordForLockedOutUser(TestKeycloak.LOCKED_OUT_PASSWORD)).isTrue();

    // Twice the limit of 5, in case Keycloak is still counting when the last one is sent.
    for (int i = 0; i < 10; i++) {
      assertThat(enterPasswordForLockedOutUser("wrong")).isFalse();
    }
    assertThat(enterPasswordForLockedOutUser(TestKeycloak.LOCKED_OUT_PASSWORD)).isFalse();
  }

  private boolean enterPasswordForLockedOutUser(String password) {
    Page loginPage = wallet.open(WalletSignIn.authorizationRequest(Pkce.create()));
    return wallet
        .submitLogin(loginPage, TestKeycloak.LOCKED_OUT, password)
        .callbackParameters()
        .containsKey("code");
  }

  @Test
  void aRefreshReturnsANewRefreshToken() {
    Tokens first = TestKeycloak.signIn(DemoUser.ALICE);
    Tokens second = wallet.refresh(first.refreshToken()).tokens();
    Tokens third = wallet.refresh(second.refreshToken()).tokens();

    assertThat(List.of(first.refreshToken(), second.refreshToken(), third.refreshToken()))
        .doesNotHaveDuplicates();
    assertThat(third.accessTokenClaims())
        .containsEntry("sub", DemoUser.ALICE.id().toString())
        .containsEntry("aud", "ledger-api");
  }

  /** The app then asks for a password once in 8 hours, and not after every half hour unused. */
  @Test
  void aSignInLastsEightHoursEvenWhenUnused() {
    Tokens first = TestKeycloak.signIn(DemoUser.ALICE);
    Map<String, Object> claims = first.refreshTokenClaims();
    assertThat(number(claims, "exp") - number(claims, "iat")).isEqualTo(28_800);

    // Using it does not make the 8 hours start again.
    Map<String, Object> refreshed =
        wallet.refresh(first.refreshToken()).tokens().refreshTokenClaims();
    assertThat(number(refreshed, "exp")).isCloseTo(number(claims, "exp"), within(5L));
  }

  @Test
  void reusingARefreshTokenIsRefusedAndSignsThatAppOut() {
    Tokens first = TestKeycloak.signIn(DemoUser.ALICE);
    Tokens otherDevice = TestKeycloak.signIn(DemoUser.ALICE);
    Tokens second = wallet.refresh(first.refreshToken()).tokens();

    assertRefused(
        wallet.refresh(first.refreshToken()),
        "invalid_grant",
        "Maximum allowed refresh token reuse exceeded");
    // Keycloak can't tell which holder is the thief, so the newest token stops working too.
    assertRefused(wallet.refresh(second.refreshToken()), "invalid_grant", APP_SIGNED_OUT);
    assertThat(wallet.refresh(otherDevice.refreshToken()).status()).isEqualTo(200);
  }

  /** Worth knowing when building the app: a browser that keeps cookies signs in again silently. */
  @Test
  void reusingARefreshTokenDoesNotSignTheBrowserOut() {
    Pkce pkce = Pkce.create();
    Page loginPage = wallet.open(WalletSignIn.authorizationRequest(pkce));
    Page signedIn =
        wallet.submitLogin(
            loginPage, DemoUser.ALICE.username(), TestKeycloak.password(DemoUser.ALICE));
    Tokens first =
        wallet.exchange(signedIn.callbackParameters().get("code"), pkce.verifier()).tokens();
    wallet.refresh(first.refreshToken()).tokens();
    assertThat(wallet.refresh(first.refreshToken()).error()).isEqualTo("invalid_grant");

    Page again = wallet.open(WalletSignIn.authorizationRequest(Pkce.create()), signedIn.cookies());
    assertThat(again.callbackParameters()).containsKey("code");
  }

  private String authorizeAlice(Pkce pkce) {
    return wallet.authorize(pkce, DemoUser.ALICE.username(), TestKeycloak.password(DemoUser.ALICE));
  }

  private TokenResponse passwordGrant(String clientId) {
    return wallet.token(
        Map.of(
            "grant_type",
            "password",
            "client_id",
            clientId,
            "username",
            DemoUser.ALICE.username(),
            "password",
            TestKeycloak.password(DemoUser.ALICE)));
  }

  private static void assertRefused(TokenResponse response, String error, String description) {
    assertThat(response.status()).isIn(400, 401);
    assertThat(response.error()).isEqualTo(error);
    assertThat(response.errorDescription()).isEqualTo(description);
    assertThat(response.body()).doesNotContainKeys("access_token", "refresh_token");
  }

  private static long number(Map<String, Object> claims, String name) {
    return ((Number) claims.get(name)).longValue();
  }
}
