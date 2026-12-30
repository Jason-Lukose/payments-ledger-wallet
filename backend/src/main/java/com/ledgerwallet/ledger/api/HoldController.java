package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledgerwallet.ledger.api.Wallets.Payee;
import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.HoldService;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.IdempotencyKey;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class HoldController {

  /** {@code status} is the one this request produced, even if the hold has changed since. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record HoldReceipt(
      UUID holdId,
      HoldStatus status,
      @Nullable Person counterparty,
      long amountMinor,
      String currency,
      Instant expiresAt) {

    static HoldReceipt of(HoldChanged hold, @Nullable Person counterparty) {
      return new HoldReceipt(
          hold.holdId(),
          hold.status(),
          counterparty,
          hold.amount().minorUnits(),
          hold.amount().currency(),
          hold.expiresAt());
    }
  }

  /** {@code capturedMinor} is what moved. The rest of the hold went back to the payer. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CaptureReceipt(
      UUID holdId,
      HoldStatus status,
      @Nullable Person counterparty,
      long capturedMinor,
      String currency) {}

  private final HoldService holds;
  private final Wallets wallets;
  private final HoldReads reads;

  HoldController(HoldService holds, Wallets wallets, HoldReads reads) {
    this.holds = holds;
    this.wallets = wallets;
    this.reads = reads;
  }

  @Operation(summary = "Reserve money in your wallet for someone else to capture")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = HoldReceipt.class)))
  @Refusals(
      value = {ErrorCode.PROFILE_REQUIRED, ErrorCode.RECIPIENT_NOT_FOUND},
      stored = {
        Code.INSUFFICIENT_FUNDS,
        Code.CURRENCY_MISMATCH,
        Code.SAME_ACCOUNT,
        Code.TOO_MANY_HOLDS
      })
  @PostMapping("/v1/holds")
  ResponseEntity<?> createHold(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @Valid @RequestBody PaymentRequest body) {
    return wallets.withOwn(
        caller,
        wallet -> {
          Optional<Payee> payee = wallets.findPayee(body.username());
          if (payee.isEmpty()) {
            return ErrorCode.RECIPIENT_NOT_FOUND
                .problem()
                .response(); // not stored, as for a transfer
          }
          UUID to = payee.get().accountId();
          return Answers.to(
              holds.create(new CreateHoldCommand(caller.id(), key, wallet, to, body.amount())),
              HoldChanged.class,
              hold -> HoldReceipt.of(hold, payee.get().person()));
        });
  }

  @Operation(
      summary = "List the holds that you pay or receive, newest first",
      description =
          "For the next page, send nextCursor back unchanged as cursor, with the same status. Its"
              + " format may change. No hold is repeated. Holds made after the first page are not"
              + " included, and each page shows its holds as they are when it is read, so one that"
              + " changes meanwhile can be missing from a list filtered by status. Start again"
              + " without a cursor for the current list. An overdue hold counts as EXPIRED.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = HoldPage.class)))
  @Refusals({ErrorCode.PROFILE_REQUIRED, ErrorCode.VALIDATION_FAILED})
  @GetMapping("/v1/holds")
  ResponseEntity<?> listHolds(
      @AuthenticationPrincipal Caller caller,
      @RequestParam(required = false) HoldStatus status,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
      @RequestParam(required = false) @Pattern(regexp = AccountController.UUID_FORMAT)
          String cursor) {
    return wallets.withOwn(
        caller,
        wallet ->
            reads
                .page(
                    caller.id(),
                    wallet,
                    status,
                    cursor == null ? null : UUID.fromString(cursor),
                    limit)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ErrorCode.VALIDATION_FAILED.problem().response()));
  }

  @Operation(summary = "Read a hold that you pay or receive")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = HoldWithHistory.class)))
  @Refusals({ErrorCode.PROFILE_REQUIRED, ErrorCode.NOT_FOUND})
  @GetMapping("/v1/holds/{id}")
  ResponseEntity<?> getHold(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
    return wallets.withOwn(caller, _ -> Answers.foundOrNot(reads.hold(caller.id(), id)));
  }

  @Operation(summary = "Take up to the held amount, once, as the payee")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CaptureReceipt.class)))
  @Refusals(
      value = ErrorCode.PROFILE_REQUIRED,
      stored = {
        Code.HOLD_NOT_FOUND,
        Code.CURRENCY_MISMATCH,
        Code.CAPTURE_EXCEEDS_HOLD,
        Code.HOLD_EXPIRED,
        Code.HOLD_NOT_ACTIVE
      })
  @PostMapping("/v1/holds/{id}/capture")
  ResponseEntity<?> captureHold(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @PathVariable UUID id,
      @Valid @RequestBody AmountRequest body) {
    return wallets.withOwn(
        caller,
        wallet ->
            Answers.to(
                holds.capture(new CaptureHoldCommand(caller.id(), key, id, body.amount())),
                Completed.class,
                done ->
                    new CaptureReceipt(
                        id,
                        HoldStatus.CAPTURED,
                        wallets.ownerOf(done.fromAccountId()),
                        done.amount().minorUnits(),
                        done.amount().currency())));
  }

  @Operation(summary = "Give all of the held money back, as the payee")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = HoldReceipt.class)))
  @Refusals(
      value = ErrorCode.PROFILE_REQUIRED,
      stored = {Code.HOLD_NOT_FOUND, Code.HOLD_EXPIRED, Code.HOLD_NOT_ACTIVE})
  @PostMapping("/v1/holds/{id}/release")
  ResponseEntity<?> releaseHold(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @PathVariable UUID id) {
    return wallets.withOwn(
        caller,
        wallet ->
            Answers.to(
                holds.release(new ReleaseHoldCommand(caller.id(), key, id)),
                HoldChanged.class,
                hold -> HoldReceipt.of(hold, wallets.ownerOf(hold.payerAccountId()))));
  }
}
