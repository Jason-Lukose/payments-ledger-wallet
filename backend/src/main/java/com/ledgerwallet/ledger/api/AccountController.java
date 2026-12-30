package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AccountController {

  static final String UUID_FORMAT = "^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$";

  private final LedgerReads reads;
  private final ActivityReads activity;
  private final Wallets wallets;

  AccountController(LedgerReads reads, ActivityReads activity, Wallets wallets) {
    this.reads = reads;
    this.activity = activity;
    this.wallets = wallets;
  }

  @Operation(summary = "Read the balance of your own account")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = AccountBalance.class)))
  @Refusals({ErrorCode.PROFILE_REQUIRED, ErrorCode.NOT_FOUND})
  @GetMapping("/v1/accounts/{id}")
  ResponseEntity<?> getBalance(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
    return wallets.withOwn(caller, _ -> Answers.foundOrNot(reads.balance(caller.id(), id)));
  }

  // The cursor is text here because Spring reads an empty one as none. The client would get the
  // first page again, and might never stop. An empty type is refused for the same reason: it would
  // count as no filter.
  @Operation(
      summary = "Read the history of your own account, newest first",
      description =
          "For the next page, send nextCursor back unchanged as cursor, with the same types. Its"
              + " format may change. Repeat type to see several types; without it you see all.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = Activity.class)))
  @Refusals({ErrorCode.PROFILE_REQUIRED, ErrorCode.NOT_FOUND, ErrorCode.VALIDATION_FAILED})
  @GetMapping("/v1/accounts/{id}/activity")
  ResponseEntity<?> getActivity(
      @AuthenticationPrincipal Caller caller,
      @PathVariable UUID id,
      @RequestParam(required = false) @Size(min = 1) Set<@NotNull EntryType> type,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
      @RequestParam(required = false) @Pattern(regexp = UUID_FORMAT) String cursor) {
    return wallets.withOwn(
        caller,
        wallet -> {
          if (reads.balance(caller.id(), id).isEmpty()) {
            return ErrorCode.NOT_FOUND.problem().response();
          }
          return activity
              .page(
                  id,
                  type == null ? Set.of() : type,
                  cursor == null ? null : UUID.fromString(cursor),
                  limit)
              .<ResponseEntity<?>>map(ResponseEntity::ok)
              .orElseGet(() -> ErrorCode.VALIDATION_FAILED.problem().response());
        });
  }
}
