package com.ledgerwallet.ledger.service;

/**
 * A money operation gave up waiting for a lock, usually because a request with the same key, or one
 * touching the same account, is still running. This attempt moved nothing and stored nothing. Retry
 * later with the same idempotency key. (A6: this becomes HTTP 409.)
 */
public class RequestInProgressException extends RuntimeException {

  RequestInProgressException(Throwable cause) {
    super("another request is still in progress; retry later with the same key", cause);
  }
}
