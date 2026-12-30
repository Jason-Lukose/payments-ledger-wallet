package com.ledgerwallet.ledger.support;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Signs in to Keycloak the way the wallet app does: authorization code with PKCE, through the real
 * login page. {@link #signIn} does all of it. The single steps are public so that a test can get
 * one of them wrong.
 *
 * <p>Exceptions and {@code toString} never contain a password, code or token.
 */
public final class WalletSignIn {

  public static final String CLIENT_ID = "ledger-wallet";
  public static final String REDIRECT_URI = "com.ledgerwallet.app:/oauth/callback";

  private static final Pattern LOGIN_FORM_ACTION =
      Pattern.compile("action=\"([^\"]*/login-actions/authenticate[^\"]*)\"");
  private static final SecureRandom RANDOM = new SecureRandom();

  private final HttpClient http =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.NEVER)
          .connectTimeout(Duration.ofSeconds(10))
          .build();
  private final String endpoints;

  public WalletSignIn(String issuer) {
    this.endpoints = issuer + "/protocol/openid-connect";
  }

  public Tokens signIn(String username, String password) {
    Pkce pkce = Pkce.create();
    String code = authorize(pkce, username, password);
    return exchange(code, pkce.verifier()).tokens();
  }

  /** The browser half of a sign-in. Returns the code that the app would receive. */
  public String authorize(Pkce pkce, String username, String password) {
    Map<String, String> request = authorizationRequest(pkce);
    Page result = submitLogin(open(request), username, password);
    Map<String, String> callback = result.callbackParameters();
    if (!request.get("state").equals(callback.get("state")) || !callback.containsKey("code")) {
      throw new IllegalStateException("sign-in did not return a code: " + result);
    }
    return callback.get("code");
  }

  /** A correct request, in a map that the caller may change. */
  public static Map<String, String> authorizationRequest(Pkce pkce) {
    Map<String, String> request = new LinkedHashMap<>();
    request.put("response_type", "code");
    request.put("client_id", CLIENT_ID);
    request.put("redirect_uri", REDIRECT_URI);
    request.put("scope", "openid");
    request.put("state", randomText());
    request.put("code_challenge", pkce.challenge());
    request.put("code_challenge_method", "S256");
    return request;
  }

  /** Opens the sign-in page in a new browser session. */
  public Page open(Map<String, String> authorizationRequest) {
    return open(authorizationRequest, Map.of());
  }

  /** Opens it in a browser that already holds these cookies, such as those of an earlier page. */
  public Page open(Map<String, String> authorizationRequest, Map<String, String> cookies) {
    URI uri = URI.create(endpoints + "/auth?" + encode(authorizationRequest));
    HttpRequest.Builder request = HttpRequest.newBuilder(uri);
    if (!cookies.isEmpty()) {
      request.header("Cookie", cookieHeader(cookies));
    }
    return page(send(request), cookies);
  }

  public Page submitLogin(Page loginPage, String username, String password) {
    Matcher action = LOGIN_FORM_ACTION.matcher(loginPage.body());
    if (!action.find()) {
      throw new IllegalStateException("no login form: " + loginPage);
    }
    HttpRequest.Builder request =
        form(
                URI.create(action.group(1).replace("&amp;", "&")),
                Map.of("username", username, "password", password))
            .header("Cookie", cookieHeader(loginPage.cookies()));
    return page(send(request), loginPage.cookies());
  }

  public TokenResponse exchange(String code, String verifier) {
    return token(
        Map.of(
            "grant_type", "authorization_code",
            "client_id", CLIENT_ID,
            "redirect_uri", REDIRECT_URI,
            "code", code,
            "code_verifier", verifier));
  }

  public TokenResponse refresh(String refreshToken) {
    return token(
        Map.of(
            "grant_type", "refresh_token",
            "client_id", CLIENT_ID,
            "refresh_token", refreshToken));
  }

  /** Sends any request to the token endpoint. */
  public TokenResponse token(Map<String, String> parameters) {
    HttpResponse<String> response = send(form(URI.create(endpoints + "/token"), parameters));
    return new TokenResponse(response.statusCode(), JsonPath.parse(response.body()).json());
  }

  /** The secret that ties the browser half of a sign-in to the app that started it. */
  public record Pkce(String verifier, String challenge) {

    public static Pkce create() {
      String verifier = randomText();
      try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII));
        return new Pkce(verifier, base64Url(hash));
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public String toString() {
      return "Pkce[hidden]";
    }
  }

  /** What the browser shows, or the redirect it was given, which is never followed. */
  public record Page(int status, String location, String body, Map<String, String> cookies) {

    /** The parameters handed to the app, or empty if this isn't a redirect to the app. */
    public Map<String, String> callbackParameters() {
      if (location == null || !location.startsWith(REDIRECT_URI + "?")) {
        return Map.of();
      }
      String query = location.substring(location.indexOf('?') + 1);
      return Arrays.stream(query.split("&", -1))
          .map(pair -> pair.split("=", 2))
          .collect(Collectors.toMap(pair -> decode(pair[0]), pair -> decode(pair[1])));
    }

    @Override
    public String toString() {
      return "Page[status=%d, location=%s]"
          .formatted(status, location == null ? null : location.replaceFirst("\\?.*", "?..."));
    }
  }

  public record TokenResponse(int status, Map<String, Object> body) {

    public String error() {
      return (String) body.get("error");
    }

    public String errorDescription() {
      return (String) body.get("error_description");
    }

    public Tokens tokens() {
      if (status != 200) {
        throw new IllegalStateException("no tokens: " + this);
      }
      return new Tokens(
          (String) body.get("access_token"),
          (String) body.get("refresh_token"),
          ((Number) body.get("expires_in")).longValue());
    }

    @Override
    public String toString() {
      return "TokenResponse[status=%d, error=%s, description=%s]"
          .formatted(status, error(), errorDescription());
    }
  }

  public record Tokens(String accessToken, String refreshToken, long expiresInSeconds) {

    /** The claims, read without checking the signature. */
    public Map<String, Object> accessTokenClaims() {
      return claims(accessToken);
    }

    /** Only Keycloak has to understand a refresh token, but its version is readable too. */
    public Map<String, Object> refreshTokenClaims() {
      return claims(refreshToken);
    }

    private static Map<String, Object> claims(String token) {
      String payload = token.split("\\.", -1)[1];
      return JsonPath.parse(new String(Base64.getUrlDecoder().decode(payload), UTF_8)).json();
    }

    @Override
    public String toString() {
      return "Tokens[hidden]";
    }
  }

  private HttpResponse<String> send(HttpRequest.Builder request) {
    try {
      return http.send(request.timeout(Duration.ofSeconds(30)).build(), BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }

  private static Page page(HttpResponse<String> response, Map<String, String> earlierCookies) {
    Map<String, String> cookies = new LinkedHashMap<>(earlierCookies);
    for (String header : response.headers().allValues("Set-Cookie")) {
      String[] cookie = header.split(";", 2)[0].split("=", 2);
      cookies.put(cookie[0], cookie[1]);
    }
    return new Page(
        response.statusCode(),
        response.headers().firstValue("Location").orElse(null),
        response.body(),
        cookies);
  }

  // By hand, because Keycloak marks its cookies Secure even on http://localhost. Browsers accept
  // that for localhost, but Java's CookieManager would not send them back.
  private static String cookieHeader(Map<String, String> cookies) {
    return cookies.entrySet().stream()
        .map(cookie -> cookie.getKey() + "=" + cookie.getValue())
        .collect(Collectors.joining("; "));
  }

  private static HttpRequest.Builder form(URI uri, Map<String, String> fields) {
    return HttpRequest.newBuilder(uri)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(BodyPublishers.ofString(encode(fields)));
  }

  private static String encode(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), UTF_8))
        .collect(Collectors.joining("&"));
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, UTF_8);
  }

  private static String randomText() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return base64Url(bytes);
  }

  private static String base64Url(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
