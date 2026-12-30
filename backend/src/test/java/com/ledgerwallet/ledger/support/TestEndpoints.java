package com.ledgerwallet.ledger.support;

import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.ServiceFailures;
import com.ledgerwallet.ledger.web.ApiProblem;
import com.ledgerwallet.ledger.web.MoneyErrors;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints that exist only in tests. {@code @TestComponent} keeps them out of other contexts. */
@TestComponent
@RestController
@Hidden // from the OpenAPI document
public class TestEndpoints {

  /** Put in every unexpected failure, so that a test can look for it in the response. */
  public static final String SECRET = "secret-from-inside";

  private final JdbcClient jdbc;

  TestEndpoints(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record Payment(@Positive long amount) {}

  @GetMapping("/test/caller")
  Caller caller(@AuthenticationPrincipal Caller caller) {
    return caller;
  }

  /** Under the path that only operators may use. */
  @GetMapping("/v1/entries/test")
  Caller operatorOnly(@AuthenticationPrincipal Caller caller) {
    return caller;
  }

  @PostMapping("/test/payments")
  Payment pay(
      @RequestHeader("Idempotency-Key") @Size(max = 255) String key,
      @Valid @RequestBody Payment payment) {
    return payment;
  }

  @GetMapping("/test/numbers/{number}")
  long number(@PathVariable long number) {
    return number;
  }

  @GetMapping("/test/refusals/{code}")
  ResponseEntity<ApiProblem> refusal(@PathVariable MoneyResult.Code code) {
    return MoneyErrors.problem(code).response();
  }

  @GetMapping("/test/failures/{kind}")
  void fail(@PathVariable String kind) {
    switch (kind) {
      case "bug" -> throw new IllegalStateException(SECRET);
      case "bad-sql" -> jdbc.sql("SELECT * FROM " + SECRET.replace('-', '_')).query().listOfRows();
      case "in-progress" -> throw ServiceFailures.requestInProgress();
      case "conflict" -> raise("40001");
      case "deadlock" -> raise("40P01");
      case "hold-just-expired" -> raise("LG007");
      case "broken-ledger-rule" -> raise("LG001");
      case "connection-lost" -> raise("08006");
      case "shutdown" -> raise("57P01");
      case "no-connection" -> JdbcClient.create(unreachable()).sql("SELECT 1").query().listOfRows();
      case "no-transaction" ->
          new TransactionTemplate(new JdbcTransactionManager(unreachable()))
              .executeWithoutResult(status -> {});
      default -> throw new IllegalArgumentException(kind);
    }
  }

  // PostgreSQL raises the error itself, so Spring translates it as it would a real one.
  private void raise(String sqlState) {
    jdbc.sql(
            "DO $$ BEGIN RAISE EXCEPTION '"
                + SECRET
                + "' USING ERRCODE = '"
                + sqlState
                + "'; END $$")
        .update();
  }

  private static DriverManagerDataSource unreachable() {
    return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/" + SECRET, "nobody", "");
  }
}
