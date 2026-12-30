package com.ledgerwallet.ledger.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for tests that use the API. The application trusts {@link TestIssuer}, so signing in
 * takes no Keycloak. All subclasses share one running application.
 */
public abstract class ApiTestBase extends HttpTestBase {

  @DynamicPropertySource
  static void issuer(DynamicPropertyRegistry registry) {
    registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", TestIssuer::uri);
  }
}
