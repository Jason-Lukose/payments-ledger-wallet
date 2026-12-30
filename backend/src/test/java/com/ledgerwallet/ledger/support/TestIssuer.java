package com.ledgerwallet.ledger.support;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

/**
 * Stands in for Keycloak: signs tokens with its own key and publishes that key at the same path.
 * Tests can therefore make a token with exactly one thing wrong, or for a user who isn't in the
 * realm, and they don't wait for a container.
 */
public final class TestIssuer {

  public static final RSAKey KEY = newKey("test-key");

  private static final HttpServer SERVER = start();
  private static volatile boolean down;

  private TestIssuer() {}

  public static String uri() {
    return "http://localhost:%d/realms/ledger".formatted(SERVER.getAddress().getPort());
  }

  /** While down, every request for the keys fails. */
  public static void setDown(boolean isDown) {
    down = isDown;
  }

  /** The claims that Keycloak puts in an ordinary user's access token. */
  public static JWTClaimsSet.Builder claims(UUID subject, String username, String displayName) {
    Instant now = Instant.now();
    return new JWTClaimsSet.Builder()
        .issuer(uri())
        .audience("ledger-api")
        .subject(subject.toString())
        .issueTime(Date.from(now))
        .expirationTime(Date.from(now.plusSeconds(300)))
        .claim("typ", "Bearer")
        .claim("azp", WalletSignIn.CLIENT_ID)
        .claim("preferred_username", username)
        .claim("name", displayName);
  }

  public static String token(UUID subject, String username, String displayName) {
    return sign(claims(subject, username, displayName));
  }

  public static String operatorToken() {
    return operatorToken(UUID.randomUUID(), "operator", "Operator");
  }

  public static String operatorToken(UUID subject, String username, String displayName) {
    return sign(
        claims(subject, username, displayName)
            .claim("realm_access", Map.of("roles", new String[] {"operator"})));
  }

  public static String sign(JWTClaimsSet.Builder claims) {
    return sign(claims, KEY);
  }

  public static String sign(JWTClaimsSet.Builder claims, RSAKey key) {
    try {
      return sign(claims, JWSAlgorithm.RS256, key.getKeyID(), new RSASSASigner(key));
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String sign(
      JWTClaimsSet.Builder claims, JWSAlgorithm algorithm, String keyId, JWSSigner signer) {
    SignedJWT token =
        new SignedJWT(new JWSHeader.Builder(algorithm).keyID(keyId).build(), claims.build());
    try {
      token.sign(signer);
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
    return token.serialize();
  }

  public static RSAKey newKey(String keyId) {
    try {
      return new RSAKeyGenerator(2048).keyID(keyId).generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  private static HttpServer start() {
    byte[] keys = new JWKSet(KEY.toPublicJWK()).toString().getBytes(UTF_8);
    try {
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext(
          "/realms/ledger/protocol/openid-connect/certs",
          exchange -> {
            try (exchange) {
              if (down) {
                exchange.sendResponseHeaders(503, -1);
                return;
              }
              exchange.getResponseHeaders().set("Content-Type", "application/json");
              exchange.sendResponseHeaders(200, keys.length);
              exchange.getResponseBody().write(keys);
            }
          });
      server.start();
      return server;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
