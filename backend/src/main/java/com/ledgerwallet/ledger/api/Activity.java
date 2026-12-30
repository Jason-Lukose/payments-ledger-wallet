package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledgerwallet.ledger.domain.EntryType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One page of an account's history. {@code nextCursor} is left out on the last page. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record Activity(List<ActivityItem> items, @Nullable String nextCursor) {

  /**
   * One movement of money. Reservations are not listed, because they move nothing. The amounts of
   * all items therefore add up to the posted balance.
   *
   * @param entryId a reference that a user can quote to an operator, who needs it for a reversal.
   *     Only an operator can do anything with it.
   * @param amountMinor negative when money left the account
   * @param counterparty left out for deposits and fees, which have no other person
   * @param transferId the transfer that was made, refunded, charged for or reversed
   * @param holdId the hold that was captured, or whose capture was reversed
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ActivityItem(
      UUID entryId,
      EntryType type,
      long amountMinor,
      String currency,
      Instant createdAt,
      @Nullable Person counterparty,
      @Nullable UUID transferId,
      @Nullable UUID holdId) {}
}
