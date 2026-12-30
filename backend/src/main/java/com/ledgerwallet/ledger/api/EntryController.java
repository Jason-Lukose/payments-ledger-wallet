package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.IdempotencyKey;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Only operators get here: {@code SecurityConfiguration} guards everything under /v1/entries. */
@RestController
class EntryController {

  /** {@code entryId} is the new entry. It says nothing about whose money it was. */
  record ReversalReceipt(UUID entryId, UUID reversedEntryId, long amountMinor, String currency) {}

  private final ReversalService reversals;

  EntryController(ReversalService reversals) {
    this.reversals = reversals;
  }

  @Operation(
      summary = "Undo an entry, as an operator",
      description = "The entry's id is in the activity of the users it concerns, who can quote it.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = ReversalReceipt.class)))
  @Refusals(
      value = ErrorCode.FORBIDDEN,
      stored = {
        Code.ENTRY_NOT_FOUND,
        Code.OWN_ENTRY_REVERSAL,
        Code.ENTRY_NOT_REVERSIBLE,
        Code.ALREADY_REVERSED,
        Code.ALREADY_REFUNDED,
        Code.REVERSAL_INSUFFICIENT_FUNDS
      })
  @PostMapping("/v1/entries/{id}/reversal")
  ResponseEntity<?> reverseEntry(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @PathVariable UUID id) {
    return Answers.to(
        reversals.reverse(new ReversalCommand(caller.id(), key, id)),
        Completed.class,
        done ->
            new ReversalReceipt(
                done.entryId(), id, done.amount().minorUnits(), done.amount().currency()));
  }
}
