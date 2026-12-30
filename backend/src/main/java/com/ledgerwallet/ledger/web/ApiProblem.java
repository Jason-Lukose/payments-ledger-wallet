package com.ledgerwallet.ledger.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * The body of every error, in the standard {@code application/problem+json} format plus a {@code
 * code} that clients can rely on.
 *
 * <p>Not Spring's {@code ProblemDetail}, because Spring adds the request path to that, and paths
 * contain account ids.
 *
 * @param errorId finds the matching log line; null, and left out, when nothing was logged
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiProblem(
    String title, int status, String code, String detail, @Nullable UUID errorId) {

  static ApiProblem of(HttpStatus status, String code, String detail) {
    return new ApiProblem(status.getReasonPhrase(), status.value(), code, detail, null);
  }

  ApiProblem withErrorId(UUID id) {
    return new ApiProblem(title, status, code, detail, id);
  }

  public ResponseEntity<ApiProblem> response() {
    return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(this);
  }
}
