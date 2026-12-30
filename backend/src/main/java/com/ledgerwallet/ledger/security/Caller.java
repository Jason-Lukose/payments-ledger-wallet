package com.ledgerwallet.ledger.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Who is making this request, taken only from the checked access token. A controller receives it
 * with {@code @AuthenticationPrincipal Caller caller}.
 *
 * @param id the token's subject, and the {@code owner_id} of this user's accounts
 */
public record Caller(UUID id, String username, String displayName, boolean operator) {

  static final String OPERATOR = "OPERATOR";

  /** Called after {@link SecurityConfiguration} has validated the claims used here. */
  static JwtAuthenticationToken authenticate(Jwt token) {
    String username = token.getClaimAsString("preferred_username");
    // Keycloak leaves the name out for a user who has none.
    String name = token.hasClaim("name") ? token.getClaimAsString("name") : username;
    boolean operator = hasOperatorRole(token);
    Caller caller = new Caller(UUID.fromString(token.getSubject()), username, name, operator);
    List<GrantedAuthority> authorities =
        operator ? List.of(new SimpleGrantedAuthority("ROLE_" + OPERATOR)) : List.of();
    return new JwtAuthenticationToken(token, caller, authorities);
  }

  // Only this one role is recognised, so a role added in Keycloak later grants nothing here. The
  // claim is absent for a user without roles.
  private static boolean hasOperatorRole(Jwt token) {
    return token.getClaim("realm_access") instanceof Map<?, ?> access
        && access.get("roles") instanceof Collection<?> roles
        && roles.contains("operator");
  }

  /** Without the names, which must not be logged. Spring Security prints this at DEBUG. */
  @Override
  public String toString() {
    return "Caller[id=" + id + ", operator=" + operator + "]";
  }
}
