package com.ledgerwallet.ledger.support;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/**
 * One Keycloak, shared by the whole test run and set up from the same realm file as local
 * development. It starts when a test first uses this class, so tests that don't sign in never wait
 * for it.
 *
 * <p>Failed sign-ins count towards a lockout that other tests would run into: two within a second
 * lock that user for a minute.
 */
public final class TestKeycloak {

  private static final Map<DemoUser, String> PASSWORDS = new EnumMap<>(DemoUser.class);

  // Same version as compose.yaml.
  private static final GenericContainer<?> KEYCLOAK =
      new GenericContainer<>("quay.io/keycloak/keycloak:26.8.4")
          .withCommand("start-dev", "--import-realm")
          .withEnv("KC_DB", "dev-mem")
          .withCopyFileToContainer(
              MountableFile.forHostPath("keycloak/ledger-realm.json", 0644),
              "/opt/keycloak/data/import/ledger-realm.json")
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
