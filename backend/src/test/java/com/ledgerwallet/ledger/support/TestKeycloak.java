package com.ledgerwallet.ledger.support;

import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/**
 * One Keycloak, shared by the whole test run and set up from the same realm file as local
 * development. It starts when a test first uses this class, so tests that don't sign in never wait
 * for it.
 *
 * <p>Failed sign-ins count towards a lockout that other tests would run into, so the lockout test
 * has a user of its own, {@link #LOCKED_OUT}, who is not in the realm file.
 */
public final class TestKeycloak {

  public static final String LOCKED_OUT = "lockout-test";
  public static final String LOCKED_OUT_PASSWORD = UUID.randomUUID().toString();

  private static final Map<DemoUser, String> PASSWORDS = new EnumMap<>(DemoUser.class);

  // Same version as compose.yaml.
  private static final GenericContainer<?> KEYCLOAK =
      new GenericContainer<>("quay.io/keycloak/keycloak:26.8.4")
          .withCommand("start-dev", "--import-realm")
          .withEnv("KC_DB", "dev-mem")
          .withCopyToContainer(
              Transferable.of(realm()), "/opt/keycloak/data/import/ledger-realm.json")
          // The heap is sized as a share of this.
          .withCreateContainerCmdModifier(
              command -> command.getHostConfig().withMemory(1024L * 1024 * 1024))
          .withExposedPorts(8080)
          // Answers only once the realm has been imported.
          .waitingFor(Wait.forHttp("/realms/ledger").forPort(8080))
          .withStartupTimeout(Duration.ofMinutes(3));

  static {
    for (DemoUser user : DemoUser.values()) {
      String password = UUID.randomUUID().toString();
      PASSWORDS.put(user, password);
      KEYCLOAK.withEnv(user.passwordVariable(), password);
    }
    KEYCLOAK.start();
  }

  private TestKeycloak() {}

  /** The real realm file with one more user. */
  private static String realm() {
    Map<String, Object> user =
        Map.of(
            "username",
            LOCKED_OUT,
            "firstName",
            "Lockout",
            "lastName",
            "Test",
            "email",
            "lockout@ledger.test",
            "enabled",
            true,
            "credentials",
            List.of(Map.of("type", "password", "value", LOCKED_OUT_PASSWORD)));
    try {
      return JsonPath.parse(Path.of("keycloak/ledger-realm.json").toFile())
          .add("$.users", user)
          .jsonString();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The {@code iss} of every token, and the base of all endpoints. */
  public static String issuer() {
    return "http://%s:%d/realms/ledger".formatted(KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));
  }

  public static String password(DemoUser user) {
    return PASSWORDS.get(user);
  }

  /** Signs in as the wallet app does, in a new session each time. */
  public static WalletSignIn.Tokens signIn(DemoUser user) {
    return new WalletSignIn(issuer()).signIn(user.username(), password(user));
  }
}
