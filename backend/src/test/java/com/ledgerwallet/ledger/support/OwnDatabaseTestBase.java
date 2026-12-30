package com.ledgerwallet.ledger.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for tests that reconcile the whole ledger. Each test class gets a new, empty database
 * in the shared container, so it never sees rows from other classes.
 *
 * <p>The context is closed after each class. Otherwise Spring would reuse it, and its database, for
 * the next class.
 */
// No web server: most tests call the services directly. ApiTestBase is for the ones that use HTTP.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class OwnDatabaseTestBase {

  protected static final String OWNER_PASSWORD = PostgresTestBase.OWNER_PASSWORD;
  protected static final String APP_PASSWORD = PostgresTestBase.APP_PASSWORD;

  /** JDBC URL of the current class's database, for connections made outside the application. */
  protected static String databaseUrl;

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    databaseUrl = createDatabase();
    registry.add("spring.datasource.url", () -> databaseUrl);
    registry.add("spring.datasource.password", () -> APP_PASSWORD);
    registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
  }

  /** To the current class's database. */
  protected static Connection superuserConnection() throws SQLException {
    return DriverManager.getConnection(
        databaseUrl, PostgresTestBase.SUPERUSER, PostgresTestBase.SUPERUSER_PASSWORD);
  }

  private static String createDatabase() {
    String name = "test_" + UUID.randomUUID().toString().replace("-", "");
    try (Connection superuser = PostgresTestBase.superuserConnection();
        Statement statement = superuser.createStatement()) {
      statement.execute("CREATE DATABASE " + name + " OWNER ledger_owner");
    } catch (SQLException e) {
      throw new IllegalStateException("could not create a test database", e);
    }
    return "jdbc:postgresql://%s:%d/%s"
        .formatted(
            PostgresTestBase.POSTGRES.getHost(),
            PostgresTestBase.POSTGRES.getMappedPort(5432),
            name);
  }
}
