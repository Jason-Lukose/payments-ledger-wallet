package com.ledgerwallet.ledger.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Duration;
import java.util.stream.Collectors;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.JwkSetUriJwtDecoderBuilderCustomizer;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Where the public keys that check tokens come from. They are fetched from Keycloak once and kept.
 * A token that names an unknown key makes the application fetch them again, because Keycloak may
 * have started to use a new one.
 *
 * <p>Spring would do that for every such token, and anyone can make those up without signing in. So
 * this uses the same library's own source instead, which can limit how often it asks.
 */
@Configuration(proxyBeanMethods = false)
class SigningKeys {

  /**
   * At most two fetches in this time. While strangers use those up, a token signed with a key that
   * Keycloak has only just introduced is answered "try again" for up to this long. Tokens signed
   * with a known key are never affected.
   */
  private static final Duration LIMIT_INTERVAL = Duration.ofSeconds(10);

  private static final int TIMEOUT_MILLIS = 3_000;

  @Bean
  JwkSetUriJwtDecoderBuilderCustomizer limitedKeyFetches(OAuth2ResourceServerProperties properties)
      throws MalformedURLException {
    OAuth2ResourceServerProperties.Jwt settings = properties.getJwt();
    JWKSource<SecurityContext> keys =
        JWKSourceBuilder.create(
                URI.create(settings.getJwkSetUri()).toURL(),
                new DefaultResourceRetriever(
                    TIMEOUT_MILLIS, TIMEOUT_MILLIS, JWKSourceBuilder.DEFAULT_HTTP_SIZE_LIMIT))
            .cacheForever()
            .rateLimited(LIMIT_INTERVAL.toMillis())
            .build();
    var algorithms =
        settings.getJwsAlgorithms().stream().map(JWSAlgorithm::parse).collect(Collectors.toSet());
    return decoder ->
        decoder.jwtProcessorCustomizer(processor ->
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(algorithms, keys)));
  }
}
