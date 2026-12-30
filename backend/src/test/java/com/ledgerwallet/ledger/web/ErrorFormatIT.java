package com.ledgerwallet.ledger.web;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.support.ApiTestBase;
import com.ledgerwallet.ledger.support.TestEndpoints;
import com.ledgerwallet.ledger.support.TestIssuer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Every kind of error, over real HTTP: the same shape, a stable code, and nothing internal. */
@ExtendWith(OutputCaptureExtension.class)
class ErrorFormatIT extends ApiTestBase {

  private static final String KEY = "key-that-must-not-be-echoed";

  private final String token = TestIssuer.token(UUID.randomUUID(), "tess", "Tess Example");

  @ParameterizedTest
  @EnumSource(MoneyResult.Code.class)
  void everyRefusedMoneyOperationHasAStatusAndItsOwnCode(MoneyResult.Code code) {
    int status = code.name().endsWith("_NOT_FOUND") ? 404 : 422;

    assertProblem(get("/test/refusals/" + code, token), status, code.name());
  }

  /** Otherwise the tests below would pass even if this request were wrong in other ways. */
  @Test
  void theCorrectRequestIsAccepted() {
    assertThat(send(payment("{\"amount\": 1}").header("Idempotency-Key", KEY)).statusCode())
        .isEqualTo(200);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"amount\": ", "", "[]", "{\"amount\": \"lots\"}"})
  void anUnreadableBody(String body) {
    assertProblem(send(payment(body).header("Idempotency-Key", KEY)), 400, "MALFORMED_REQUEST");
  }

  @Test
  void anInvalidValue() {
    assertProblem(
        send(payment("{\"amount\": -1}").header("Idempotency-Key", KEY)), 400, "VALIDATION_FAILED");
    assertProblem(
        send(payment("{\"amount\": 1}").header("Idempotency-Key", KEY.repeat(20))),
        400,
        "VALIDATION_FAILED");
  }

  @Test
  void aMissingHeader() {
    assertProblem(send(payment("{\"amount\": 1}")), 400, "MISSING_HEADER");
  }

  @Test
  void aPathVariableOfTheWrongType() {
    assertProblem(get("/test/numbers/abc", token), 400, "MALFORMED_REQUEST");
  }

  @Test
  void aQueryThatCannotBeDecoded(CapturedOutput log) throws IOException {
    String path = "/v1/accounts/" + UUID.randomUUID() + "/activity?cursor=not-for-the-log%zz";

    assertThat(sendByHand("GET " + path + " HTTP/1.1\r\nAuthorization: Bearer " + token))
        .startsWith("HTTP/1.1 400")
        .contains("\"code\":\"MALFORMED_REQUEST\"");
    assertThat(log.getOut()).doesNotContain("not-for-the-log");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/", "/v1/nothing", "/error", "/test/caller/", "/v3/api-docs"})
  void anUnknownPath(String path) {
    assertProblem(get(path, token), 404, "NOT_FOUND");
  }

  // The first two are refused by Tomcat and the others by Spring's firewall, all before any token
  // is
  // checked.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1/recipients/a%2Fb",
        "/v1/recipients/a%00b",
        "/v1/recipients/a%25b",
        "/v1;x=1/me"
      })
  void aSuspiciousPath(String path) {
    assertProblem(get(path, token), 400, "MALFORMED_REQUEST");
  }

  @Test
  void aRequestThatIsNotValidHttp(CapturedOutput log) throws IOException {
    assertThat(sendByHand("GET /a|b HTTP/1.1"))
        .startsWith("HTTP/1.1 400")
        .contains("Content-Type: application/problem+json", "\"code\":\"MALFORMED_REQUEST\"")
        .doesNotContain("errorId", "Exception");
    assertThat(log.getOut()).doesNotContain("Request failed with");
  }

  /**
   * Anyone can do this without signing in, so by default it must not be logged. Someone who looks
   * for the cause of a failure can turn on one line, which holds nothing that the client sent.
   */
  @Test
  void aClientThatHangsUpHalfway(CapturedOutput log) throws Exception {
    LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
    String logger = ContainerErrorController.class.getName();
    String line = "A request could not be read: ";
    try {
      sendHalfABody();
      assertThat(log.getOut()).doesNotContain(line, "Request failed with");

      logging.setLogLevel(logger, LogLevel.DEBUG);
      sendHalfABody();
      assertThat(log.getOut()).contains(line).doesNotContain("Request failed with", "half-a-body");
    } finally {
      logging.setLogLevel(logger, null);
    }
  }

  private void sendHalfABody() throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket
          .getOutputStream()
          .write(
              ("POST /test/payments HTTP/1.1\r\nHost: test\r\nIdempotency-Key: k\r\n"
                      + "Authorization: Bearer "
                      + token
                      + "\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n"
                      + "{\"half-a-body")
                  .getBytes(UTF_8));
      socket.shutdownOutput();
      assertThat(new String(socket.getInputStream().readAllBytes(), UTF_8))
          .startsWith("HTTP/1.1 400")
          .contains("MALFORMED_REQUEST");
    }
  }

  @Test
  void theWrongMethod() {
    HttpResponse<String> response = send(request("/v1/me", token).DELETE());

    assertProblem(response, 405, "METHOD_NOT_ALLOWED");
    assertThat(response.headers().firstValue("Allow"))
        .hasValueSatisfying(allowed -> assertThat(allowed).contains("GET"));
    assertProblem(
        send(request("/v1/me", token).method("MADEUP", BodyPublishers.noBody())),
        400,
        "MALFORMED_REQUEST");
  }

  @Test
  void theWrongMediaType() {
    assertProblem(
        send(
            request("/test/payments", token)
                .header("Content-Type", "text/plain")
                .header("Idempotency-Key", KEY)
                .POST(BodyPublishers.ofString("1"))),
        415,
        "UNSUPPORTED_MEDIA_TYPE");
    assertProblem(
        send(request("/test/caller", token).header("Accept", "application/xml")),
        406,
        "NOT_ACCEPTABLE");
  }

  // A browser's Accept header must not bring back an HTML page or a redirect to a login form.
  @ParameterizedTest
  @ValueSource(strings = {"text/html", "application/json", "*/*"})
  void notSignedIn(String accept) {
    HttpResponse<String> response = send(request("/v1/me").header("Accept", accept));

    assertProblem(response, 401, "UNAUTHENTICATED");
    assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
  }

  @Test
  void notAnOperator() {
    assertProblem(get("/v1/entries/test", token), 403, "FORBIDDEN");
  }

  @Test
  void theSameRequestStillRunning() {
    assertProblem(get("/test/failures/in-progress", token), 409, "REQUEST_IN_PROGRESS");
  }

  @ParameterizedTest
  @CsvSource({
    "bug, 500, INTERNAL_ERROR",
    "bad-sql, 500, INTERNAL_ERROR",
    "conflict, 503, SERVICE_UNAVAILABLE",
    "deadlock, 503, SERVICE_UNAVAILABLE",
    "broken-ledger-rule, 500, INTERNAL_ERROR",
    "hold-just-expired, 503, SERVICE_UNAVAILABLE",
    "connection-lost, 503, SERVICE_UNAVAILABLE",
    "shutdown, 503, SERVICE_UNAVAILABLE",
    "no-connection, 503, SERVICE_UNAVAILABLE",
    "no-transaction, 503, SERVICE_UNAVAILABLE"
  })
  void aFailureIsLoggedUnderTheIdThatTheClientGets(
      String kind, int status, String code, CapturedOutput log) {
    HttpResponse<String> response = get("/test/failures/" + kind, token);

    assertProblem(response, status, code);
    assertThat(JsonPath.<String>read(response.body(), "$.detail"))
        .contains("may or may not have taken effect", "same idempotency key");
    assertThat(log.getOut())
        .contains("error id " + JsonPath.read(response.body(), "$.errorId"))
        .doesNotContain(token);
  }

  /** For paths that Java's HTTP client refuses to send. */
  private String sendByHand(String request) throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket
          .getOutputStream()
          .write((request + "\r\nHost: test\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
      return new String(socket.getInputStream().readAllBytes(), UTF_8);
    }
  }

  private HttpRequest.Builder payment(String body) {
    return request("/test/payments", token)
        .header("Content-Type", "application/json")
        .POST(BodyPublishers.ofString(body));
  }

  private void assertProblem(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
    Map<String, Object> body = JsonPath.read(response.body(), "$");
    assertThat(body).containsEntry("status", status).containsEntry("code", code);
    // The fields are fixed, so a trace, path or exception name has nowhere to go but the text.
    if (status >= 500) {
      assertThat(body).containsOnlyKeys("title", "status", "code", "detail", "errorId");
    } else {
      assertThat(body).containsOnlyKeys("title", "status", "code", "detail");
    }
    assertThat(response.body())
        .doesNotContain(token, KEY, TestEndpoints.SECRET, TestEndpoints.SECRET.replace('-', '_'))
        .doesNotContainPattern("Exception|\\bat [a-z]+\\.|SELECT|springframework|postgresql");
  }
}
