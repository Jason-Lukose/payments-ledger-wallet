package com.ledgerwallet.ledger.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledgerwallet.ledger.api.Wallets.Payee;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.RefundService;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.IdempotencyKey;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
class TransferController {

  /** {@code feeMinor} was paid on top of the amount. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record TransferReceipt(
      UUID transferId,
      @Nullable Person counterparty,
      long amountMinor,
      long feeMinor,
      String currency) {}

  /** The original transfer, its sender, and how much this refund gave back. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record RefundReceipt(
      UUID transferId, @Nullable Person counterparty, long amountMinor, String currency) {}

  private final TransferService transfers;
  private final RefundService refunds;
  private final Wallets wallets;
  private final LedgerReads reads;

  TransferController(
      TransferService transfers, RefundService refunds, Wallets wallets, LedgerReads reads) {
    this.transfers = transfers;
    this.refunds = refunds;
    this.wallets = wallets;
    this.reads = reads;
  }

  @Operation(summary = "Send money from your wallet to someone else's")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TransferReceipt.class)))
  @Refusals(
      value = {ErrorCode.PROFILE_REQUIRED, ErrorCode.RECIPIENT_NOT_FOUND},
      stored = {Code.INSUFFICIENT_FUNDS, Code.CURRENCY_MISMATCH, Code.SAME_ACCOUNT})
  @PostMapping("/v1/transfers")
  ResponseEntity<?> createTransfer(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @Valid @RequestBody PaymentRequest body) {
    return wallets.withOwn(
        caller,
        wallet -> {
          Optional<Payee> payee = wallets.findPayee(body.username());
          if (payee.isEmpty()) {
            // Not stored under the key: this person may sign in for the first time a minute later.
            return ErrorCode.RECIPIENT_NOT_FOUND.problem().response();
          }
          UUID to = payee.get().accountId();
          return Answers.to(
              transfers.transfer(new TransferCommand(caller.id(), key, wallet, to, body.amount())),
              Completed.class,
              done ->
                  new TransferReceipt(
                      done.transferId(),
                      payee.get().person(),
                      done.amount().minorUnits(),
                      done.fee() == null ? 0 : done.fee().amount().minorUnits(),
                      done.amount().currency()));
        });
  }

  @Operation(summary = "Read a transfer that you sent or received")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = TransferDetails.class)))
  @Refusals({ErrorCode.PROFILE_REQUIRED, ErrorCode.NOT_FOUND})
  @GetMapping("/v1/transfers/{id}")
  ResponseEntity<?> getTransfer(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
    return wallets.withOwn(caller, _ -> Answers.foundOrNot(reads.transfer(caller.id(), id)));
  }

  @Operation(summary = "Give back some or all of a transfer that you received")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = RefundReceipt.class)))
  @Refusals(
      value = ErrorCode.PROFILE_REQUIRED,
      stored = {
        Code.TRANSFER_NOT_FOUND,
        Code.CURRENCY_MISMATCH,
        Code.ALREADY_REVERSED,
        Code.REFUND_EXCEEDS_TRANSFER,
        Code.INSUFFICIENT_FUNDS
      })
  @PostMapping("/v1/transfers/{id}/refunds")
  ResponseEntity<?> refundTransfer(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @PathVariable UUID id,
      @Valid @RequestBody AmountRequest body) {
    return wallets.withOwn(
        caller,
        wallet ->
            Answers.to(
                refunds.refund(new RefundCommand(caller.id(), key, id, body.amount())),
                Completed.class,
                done ->
                    new RefundReceipt(
                        done.transferId(),
                        wallets.ownerOf(done.toAccountId()),
                        done.amount().minorUnits(),
                        done.amount().currency())));
  }
}
