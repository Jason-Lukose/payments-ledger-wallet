package com.ledgerwallet.ledger.service;

/** Lets tests in other packages raise a failure that only this package can create. */
public final class ServiceFailures {

  private ServiceFailures() {}

  public static RequestInProgressException requestInProgress() {
    return new RequestInProgressException(new IllegalStateException("lock timeout"));
  }
}
