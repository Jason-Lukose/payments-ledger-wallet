package com.ledgerwallet.ledger.web;

import org.springframework.http.HttpStatus;

/**
 * Every error the API returns, apart from refused money operations ({@link MoneyErrors}). Clients
 * depend on the names, so never rename one. The messages are fixed text: nothing from the request
 * or an exception is ever added to them.
 */
public enum ErrorCode {
  MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "The request could not be read."),
  VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "A value in the request is missing or not allowed."),
  MISSING_HEADER(HttpStatus.BAD_REQUEST, "A required header is missing."),
  UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "A valid access token is required."),
  FORBIDDEN(HttpStatus.FORBIDDEN, "You are not allowed to do this."),
  NOT_FOUND(HttpStatus.NOT_FOUND, "There is nothing here, or it is not yours."),
  RECIPIENT_NOT_FOUND(HttpStatus.NOT_FOUND, "Nobody with this username has a wallet."),
  METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "This address does not support that method."),
  NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE, "Responses are only available as JSON."),
  USERNAME_TAKEN(HttpStatus.CONFLICT, "Another user already has this username."),
  REQUEST_IN_PROGRESS(
      HttpStatus.CONFLICT,
      "An earlier request is still in progress. Try again shortly with the same idempotency key."),
  PAYLOAD_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "The request is too large."),
  UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Send the request body as JSON."),
  PROFILE_NOT_ALLOWED(
      HttpStatus.UNPROCESSABLE_CONTENT,
      "This username or display name cannot be used for a wallet."),
  PROFILE_REQUIRED(
      HttpStatus.UNPROCESSABLE_CONTENT, "You have no wallet yet. Open it first with GET /v1/me."),
  TOO_MANY_REQUESTS(
      HttpStatus.TOO_MANY_REQUESTS,
      "You sent too many requests, so this one was not carried out."
          + " Send it again after the number of seconds in Retry-After."),
  // The next three may follow a commit whose answer was lost, so they must not say that no money
  // moved.
  INTERNAL_ERROR(
      HttpStatus.INTERNAL_SERVER_ERROR,
      "Something went wrong, and the request may or may not have taken effect."
          + " To find out, send it again with the same idempotency key."),
  SERVICE_UNAVAILABLE(
      HttpStatus.SERVICE_UNAVAILABLE,
      "The service is busy or unavailable, and the request may or may not have taken effect."
          + " Try again shortly with the same idempotency key."),
  SIGN_IN_UNAVAILABLE(
      HttpStatus.SERVICE_UNAVAILABLE, "Access tokens cannot be checked right now. Try again.");

  private final HttpStatus status;
  private final String detail;

  ErrorCode(HttpStatus status, String detail) {
    this.status = status;
    this.detail = detail;
  }

  public ApiProblem problem() {
    return ApiProblem.of(status, name(), detail);
  }

  /** For errors raised by Spring or Tomcat, where the status is all there is to go on. */
  static ErrorCode forStatus(int status) {
    return switch (status) {
      case 404 -> NOT_FOUND;
      case 405 -> METHOD_NOT_ALLOWED;
      case 406 -> NOT_ACCEPTABLE;
      case 413 -> PAYLOAD_TOO_LARGE;
      case 415 -> UNSUPPORTED_MEDIA_TYPE;
      default -> status >= 400 && status < 500 ? MALFORMED_REQUEST : INTERNAL_ERROR;
    };
  }
}
