package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledgerwallet.ledger.domain.HoldStatus;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A hold as one of its two sides sees it.
 *
 * @param role the caller's side: only the PAYEE can capture or release
 * @param capturedMinor only once it is CAPTURED; the rest went back to the payer
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record HoldDetails(
    UUID holdId,
    Role role,
    HoldStatus status,
    @Nullable Person counterparty,
    long amountMinor,
    @Nullable Long capturedMinor,
    String currency,
    Instant createdAt,
    Instant expiresAt) {

  enum Role {
    PAYER,
    PAYEE
  }
}
