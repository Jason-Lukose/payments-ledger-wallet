package com.ledgerwallet.ledger.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;

/** Clients that announce a request body and then don't send it must not keep others waiting. */
// Four threads would be the limit if requests still shared a fixed number of them. The timeout is
// longer than the good request may take, so that it can't be what lets that request through.
@TestPropertySource(
    properties = {
      "server.tomcat.threads.max=4",
      "server.tomcat.threads.min-spare=4",
      "server.tomcat.connection-timeout=60s"
    })
class SlowClientIT extends ApiTestBase {

  private static final int SLOW_CLIENTS = 20;

  private final String token = TestIssuer.token(UUID.randomUUID(), "tess", "Tess Example");

  @Test
  void slowSignedInClientsDoNotBlockOthers() throws IOException {
    String body = "{\"amount\": 1}";
    List<Socket> slow = openWithoutBody("Authorization: Bearer " + token + "\r\n", body.length());
    try {
      assertThat(get("/test/caller", token).statusCode()).isEqualTo(200);

      // All of them were still being served meanwhile: each gets its answer once it sends its body.
      for (Socket client : slow) {
        client.getOutputStream().write(body.getBytes(UTF_8));
        assertThat(firstLine(client)).isEqualTo("HTTP/1.1 200 ");
      }
    } finally {
      close(slow);
    }
  }

  /** They are refused at once, but the server then waits for the rest of what they announced. */
  @Test
  void slowClientsWithoutATokenDoNotBlockOthers() throws IOException {
    List<Socket> slow = openWithoutBody("", 1_000);
    try {
      for (Socket client : slow.subList(0, 4)) {
        assertThat(firstLine(client)).isEqualTo("HTTP/1.1 401 ");
      }
      assertThat(get("/test/caller", token).statusCode()).isEqualTo(200);
    } finally {
      close(slow);
    }
  }

  /**
   * Why server.tomcat.max-swallow-size is not 0: the answer can be lost if the server hangs up
   * early.
   */
  @ParameterizedTest
  @ValueSource(ints = {9_000, 100_000, 1_000_000})
  void aClientThatSendsALargeBodyStillGetsItsAnswer(int bytes) {
    String body = " ".repeat(bytes);
    for (int i = 0; i < 20; i++) {
      HttpResponse<String> tooLarge =
          send(
              request("/test/payments", token)
                  .header("Content-Type", "application/json")
                  .header("Idempotency-Key", "k")
                  .POST(BodyPublishers.ofString(body)));
      assertThat(tooLarge.statusCode()).isEqualTo(413);
      HttpResponse<String> notSignedIn =
          send(request("/test/payments").POST(BodyPublishers.ofString(body)));
      assertThat(notSignedIn.statusCode()).isEqualTo(401);
    }
  }

  private List<Socket> openWithoutBody(String header, int announced) throws IOException {
    String request =
        "POST /test/payments HTTP/1.1\r\nHost: test\r\nIdempotency-Key: k\r\n"
            + header
            + "Content-Type: application/json\r\nContent-Length: %d\r\n\r\n".formatted(announced);
    List<Socket> clients = new ArrayList<>();
    for (int i = 0; i < SLOW_CLIENTS; i++) {
      Socket client = new Socket(InetAddress.getLoopbackAddress(), port);
      clients.add(client);
      client.setSoTimeout(30_000);
      client.getOutputStream().write(request.getBytes(UTF_8));
    }
    return clients;
  }

  private static String firstLine(Socket client) throws IOException {
    StringBuilder line = new StringBuilder();
    for (int c = client.getInputStream().read(); c != '\r' && c != -1; ) {
      line.append((char) c);
      c = client.getInputStream().read();
    }
    return line.toString();
  }

  private static void close(List<Socket> clients) throws IOException {
    for (Socket client : clients) {
      client.close();
    }
  }
}
