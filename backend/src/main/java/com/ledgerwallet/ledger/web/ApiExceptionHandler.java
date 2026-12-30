package com.ledgerwallet.ledger.web;

import com.ledgerwallet.ledger.service.RequestInProgressException;
import java.util.UUID;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns exceptions into {@link ApiProblem}s. The parent class recognises Spring's own exceptions
 * and picks their status and headers; only the body is replaced here.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
    ErrorCode code =
        status.is5xxServerError()
            ? ErrorCode.INTERNAL_ERROR
            : switch (ex) {
              case MethodArgumentNotValidException e -> ErrorCode.VALIDATION_FAILED;
              case HandlerMethodValidationException e -> ErrorCode.VALIDATION_FAILED;
              case MissingRequestHeaderException e -> ErrorCode.MISSING_HEADER;
              default -> ErrorCode.forStatus(status.value());
            };
    ApiProblem problem =
        code == ErrorCode.INTERNAL_ERROR ? logged(code.problem(), ex) : code.problem();
    HttpHeaders all = new HttpHeaders(headers); // keeps Allow on a 405
    all.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
    return super.handleExceptionInternal(
        ex, problem, all, HttpStatusCode.valueOf(problem.status()), request);
  }

  @ExceptionHandler
  ResponseEntity<ApiProblem> inProgress(RequestInProgressException ex) {
    return ErrorCode.REQUEST_IN_PROGRESS.problem().response();
  }

  /**
   * A query or form that Tomcat could not decode, such as {@code ?cursor=%zz}. It is the client's
   * mistake, and it is not logged, because the exception quotes what the client sent.
   */
  @ExceptionHandler
  ResponseEntity<ApiProblem> unreadableParameter(InvalidParameterException ex) {
    return ErrorCode.MALFORMED_REQUEST.problem().response();
  }

  /** No connection, a connection lost midway, or conflicts that outlasted every retry. */
  @ExceptionHandler({
    CannotCreateTransactionException.class,
    TransactionSystemException.class,
    NonTransientDataAccessResourceException.class,
    RecoverableDataAccessException.class,
    TransientDataAccessException.class
  })
  ResponseEntity<ApiProblem> databaseUnavailable(Exception ex) {
    return logged(ErrorCode.SERVICE_UNAVAILABLE.problem(), ex).response();
  }

  /**
   * A hold's deadline passed while it was being captured, so everything rolled back. The same
   * request sent again is told that the hold expired.
   */
  @ExceptionHandler
  ResponseEntity<ApiProblem> refusedByDatabaseRule(UncategorizedSQLException ex) {
    boolean holdJustExpired = "LG007".equals(ex.getSQLException().getSQLState());
    return holdJustExpired ? databaseUnavailable(ex) : unexpected(ex);
  }

  @ExceptionHandler
  ResponseEntity<ApiProblem> unexpected(Exception ex) {
    return logged(ErrorCode.INTERNAL_ERROR.problem(), ex).response();
  }

  /** The exception goes to the log only. The client gets an id that finds it there. */
  static ApiProblem logged(ApiProblem problem, Throwable cause) {
    UUID id = UUID.randomUUID();
    LOG.error("Request failed with {}, error id {}", problem.code(), id, cause);
    return problem.withErrorId(id);
  }
}
