package com.ledgerwallet.ledger.security;

import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.ProblemWriter;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.server.resource.web.OAuth2ProtectedResourceMetadataFilter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;

/**
 * Every request needs a valid access token from Keycloak, and nothing is remembered between
 * requests. The signature, algorithm, issuer and audience checks are configured in {@code
 * application.yaml}; Spring Boot adds the validators below to them.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class SecurityConfiguration {

  // Covers small differences between this clock and Keycloak's. Every second also extends a stolen
  // token's 5 minutes, so it is half of Spring's default.
  private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

  @Bean
  SecurityFilterChain apiSecurity(HttpSecurity http, ProblemWriter problems) {
    AuthenticationEntryPoint unauthenticated =
        (request, response, failure) -> {
          // No reason beyond the standard error code: it would help someone forging tokens.
          response.setHeader(
              HttpHeaders.WWW_AUTHENTICATE,
              failure instanceof OAuth2AuthenticationException refused
                  ? "Bearer error=\"" + refused.getError().getErrorCode() + "\""
                  : "Bearer");
          problems.write(response, ErrorCode.UNAUTHENTICATED);
        };
    AccessDeniedHandler forbidden =
        (request, response, failure) -> {
          response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"insufficient_scope\"");
          problems.write(response, ErrorCode.FORBIDDEN);
        };

    http.authorizeHttpRequests(requests ->
            requests
                // Tomcat's internal hand-over to the error controller. The original request
                // was already checked, and no client can send one of these.
                .dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers("/v1/entries/**")
                .hasRole(Caller.OPERATOR)
                // Whether something belongs to the caller is checked in the services.
                .anyRequest()
                .authenticated())
        .oauth2ResourceServer(server ->
            server
                .jwt(jwt -> jwt.jwtAuthenticationConverter(Caller::authenticate))
                .authenticationEntryPoint(unauthenticated)
                .accessDeniedHandler(forbidden))
        // Also set here because the lines above cover only some requests, depending on headers.
        .exceptionHandling(errors ->
            errors.authenticationEntryPoint(unauthenticated).accessDeniedHandler(forbidden))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        // CSRF abuses credentials that a browser attaches by itself, such as cookies. This API
        // reads
        // only the Authorization header, which another site's page cannot make a browser send.
        .csrf(AbstractHttpConfigurer::disable)
        // There is no session to end, and the default /logout answers without a token.
        .logout(AbstractHttpConfigurer::disable)
        // The other default headers only affect HTML pages or HTTPS.
        .headers(headers ->
            headers
                .defaultsDisabled()
                .cacheControl(Customizer.withDefaults())
                .contentTypeOptions(Customizer.withDefaults()));

    SecurityFilterChain chain = http.build();
    // Spring always adds a public discovery page and has no switch for it. The app doesn't need it,
    // and nothing here should answer without a token.
    chain.getFilters().removeIf(OAuth2ProtectedResourceMetadataFilter.class::isInstance);
    for (Filter filter : chain.getFilters()) {
      if (filter instanceof BearerTokenAuthenticationFilter tokens) {
        tokens.setAuthenticationFailureHandler((request, response, failure) -> {
          if (failure instanceof AuthenticationServiceException) {
            keysUnavailable(response, failure, problems);
          } else {
            unauthenticated.commence(request, response, failure);
          }
        });
      }
    }
    return chain;
  }

  /**
   * Keycloak's keys could not be fetched. The token may be fine, so this is not a 401. Spring would
   * pass the exception on to Tomcat, which logs all of it, and no sign-in is needed to cause one.
   */
  private static void keysUnavailable(
      HttpServletResponse response, AuthenticationException failure, ProblemWriter problems)
      throws IOException {
    Throwable reason = NestedExceptionUtils.getMostSpecificCause(failure);
    if (reason instanceof RateLimitReachedException) {
      // Keycloak was not even asked. Not logged, because anyone can cause any number of these.
      problems.write(response, ErrorCode.SIGN_IN_UNAVAILABLE);
    } else {
      problems.writeAndLog(response, ErrorCode.SIGN_IN_UNAVAILABLE, reason);
    }
  }

  /** Requests that Spring's firewall refuses, such as a path with an encoded slash. */
  @Bean
  RequestRejectedHandler rejectedRequests(ProblemWriter problems) {
    return (request, response, failure) -> problems.write(response, ErrorCode.MALFORMED_REQUEST);
  }

  /** Replaces Spring's default, which also accepts a token that never expires. */
  @Bean
  JwtTimestampValidator tokenLifetime() {
    JwtTimestampValidator validator = new JwtTimestampValidator(CLOCK_SKEW);
    validator.setAllowEmptyExpiryClaim(false);
    return validator;
  }

  @Bean
  OAuth2TokenValidator<Jwt> walletAccessToken() {
    return new DelegatingOAuth2TokenValidator<>(
        // Keycloak signs ID tokens with the same key. They describe a sign-in and grant nothing.
        new JwtClaimValidator<Object>("typ", "Bearer"::equals),
        // The client the token was issued to: no other client may act for a user here.
        new JwtClaimValidator<Object>("azp", "ledger-wallet"::equals),
        new JwtClaimValidator<Object>("sub", SecurityConfiguration::isUuid),
        new JwtClaimValidator<Object>("preferred_username", String.class::isInstance));
  }

  // UUID.fromString also accepts short forms such as "1-1-1-1-1", which would give two different
  // subjects the same id.
  private static boolean isUuid(Object subject) {
    try {
      return subject instanceof String text && UUID.fromString(text).toString().equals(text);
    } catch (IllegalArgumentException notAUuid) {
      return false;
    }
  }
}
