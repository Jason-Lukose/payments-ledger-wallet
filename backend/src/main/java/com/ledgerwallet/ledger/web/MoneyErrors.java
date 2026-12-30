package com.ledgerwallet.ledger.web;

import com.ledgerwallet.ledger.service.MoneyResult;
import org.springframework.http.HttpStatus;

/** Turns a refused money operation into the error that the client sees. */
public final class MoneyErrors {

  private MoneyErrors() {}

  // No default branch, on purpose: a new code does not compile until it has a status and a message.
  public static ApiProblem problem(MoneyResult.Code code) {
    return switch (code) {
      case ACCOUNT_NOT_FOUND -> missing(code, "There is no such account, or it is not yours.");
      case ENTRY_NOT_FOUND -> missing(code, "There is no such entry.");
      case HOLD_NOT_FOUND -> missing(code, "There is no such hold, or it is not yours to finish.");
      case TRANSFER_NOT_FOUND ->
          missing(code, "There is no such transfer, or it was not sent to you.");
      case INSUFFICIENT_FUNDS -> refused(code, "There is not enough money in the account.");
      case CURRENCY_MISMATCH -> refused(code, "The account uses a different currency.");
      case UNSUPPORTED_CURRENCY -> refused(code, "This currency is not supported.");
      case SAME_ACCOUNT -> refused(code, "Money cannot be sent to the account it comes from.");
      case INVALID_AMOUNT -> refused(code, "The amount is not allowed.");
      case ALREADY_REVERSED -> refused(code, "This entry has already been reversed.");
      case ENTRY_NOT_REVERSIBLE -> refused(code, "This entry cannot be reversed.");
      case REVERSAL_INSUFFICIENT_FUNDS ->
          refused(code, "An account that must give money back no longer has enough.");
      case OWN_ENTRY_REVERSAL ->
          refused(code, "This entry involves your own account. Another operator must reverse it.");
      case TOO_MANY_HOLDS ->
          refused(code, "You already have the most active holds allowed for this person.");
      case HOLD_NOT_ACTIVE -> refused(code, "This hold was already captured or released.");
      case HOLD_EXPIRED -> refused(code, "This hold has expired.");
      case CAPTURE_EXCEEDS_HOLD -> refused(code, "This is more than the amount held.");
      case REFUND_EXCEEDS_TRANSFER ->
          refused(code, "With earlier refunds, this is more than the transfer.");
      case ALREADY_REFUNDED ->
          refused(code, "This transfer was refunded, so it cannot be reversed.");
      case IDEMPOTENCY_KEY_REUSED ->
          refused(code, "This idempotency key was already used for a different request.");
    };
  }

  private static ApiProblem missing(MoneyResult.Code code, String detail) {
    return ApiProblem.of(HttpStatus.NOT_FOUND, code.name(), detail);
  }

  private static ApiProblem refused(MoneyResult.Code code, String detail) {
    return ApiProblem.of(HttpStatus.UNPROCESSABLE_CONTENT, code.name(), detail);
  }
}
