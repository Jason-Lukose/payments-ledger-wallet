package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledgerwallet.ledger.domain.HoldStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * {@link HoldDetails} and what happened to the hold, oldest first, starting with CREATED. The list
 * of holds leaves the history out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record HoldWithHistory(
    UUID holdId,
    HoldDetails.Role role,
    HoldStatus status,
    @Nullable Person counterparty,
    long amountMinor,
    @Nullable Long capturedMinor,
    String currency,
    Instant createdAt,
    Instant expiresAt,
    List<HoldEvent> history) {

  record HoldEvent(Type type, long amountMinor, Instant createdAt) {

    enum Type {
      CREATED,
      CAPTURED,
      RELEASED,
      EXPIRED,
      /** An operator undid the capture. */
      REVERSED
    }
  }

  static HoldWithHistory of(HoldDetails hold, List<HoldEvent> history) {
    return new HoldWithHistory(
        hold.holdId(),
        hold.role(),
        hold.status(),
        hold.counterparty(),
        hold.amountMinor(),
        hold.capturedMinor(),
        hold.currency(),
        hold.createdAt(),
        hold.expiresAt(),
        history);
  }
}
