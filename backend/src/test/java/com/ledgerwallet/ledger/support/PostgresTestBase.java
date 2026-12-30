package com.ledgerwallet.ledger.support;

import java.util.UUID;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Base class for tests that need real PostgreSQL. One container is shared by the whole test run and
 * is set up by the same role script as local development, so tests use the same two roles.
 */
// No web server: most tests call the services directly. ApiTestBase is for the ones that use HTTP.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
public abstract class PostgresTestBase {

  protected static final String OWNER_PASSWORD = UUID.randomUUID().toString();
  protected static final String APP_PASSWORD = UUID.randomUUID().toString();

  protected static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:18.7")
          .withDatabaseName("ledger")
          .withUsername("ledger_owner")
          .withPassword(OWNER_PASSWORD)
          .withEnv("LEDGER_APP_PASSWORD", APP_PASSWORD)
          .withCopyFileToContainer(
              MountableFile.forHostPath("db/init/01-app-role.sh", 0755),
              "/docker-entrypoint-initdb.d/01-app-role.sh");

  static {
    POSTGRES.start();
  }

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.password", () -> APP_PASSWORD);
    registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
  }
}
