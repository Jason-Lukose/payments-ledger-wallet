package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A transfer as one of its two sides sees it.
 *
 * @param feeMinor what the sender paid on top; only the sender sees it
 * @param refundedMinor how much has been given back so far
 * @param reversed whether an operator has undone it
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record TransferDetails(
    UUID transferId,
    Direction direction,
    @Nullable Person counterparty,
    long amountMinor,
    @Nullable Long feeMinor,
    long refundedMinor,
    boolean reversed,
    String currency,
    Instant createdAt) {

  enum Direction {
    SENT,
    RECEIVED
  }
}
