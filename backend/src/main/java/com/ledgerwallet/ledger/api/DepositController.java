package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.IdempotencyKey;
import com.ledgerwallet.ledger.web.Refusals;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DepositController {

  /**
   * 1,000,000.00 USD. All test money comes out of one account, whose balance must fit in a {@code
   * long}. Without a limit, one user could use up that range and stop everyone's deposits.
   */
  static final long MAX_DEPOSIT = 100_000_000;

  record DepositRequest(
      @NotNull @Positive @Max(MAX_DEPOSIT) Long amountMinor,
      @NotNull @Pattern(regexp = AmountRequest.CURRENCY) String currency) {
    /** What a client sent must not be logged. */
    @Override
    public String toString() {
      return "DepositRequest[hidden]";
    }
  }

  record DepositReceipt(long amountMinor, String currency) {}

  private final TransferService transfers;
  private final Wallets wallets;

  DepositController(TransferService transfers, Wallets wallets) {
    this.transfers = transfers;
    this.wallets = wallets;
  }

  @Operation(summary = "Add test money to your own wallet")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = DepositReceipt.class)))
  @Refusals(value = ErrorCode.PROFILE_REQUIRED, stored = Code.CURRENCY_MISMATCH)
  @PostMapping("/v1/deposits")
  ResponseEntity<?> deposit(
      @AuthenticationPrincipal Caller caller,
      @RequestHeader(IdempotencyKey.HEADER) @Pattern(regexp = IdempotencyKey.FORMAT) String key,
      @Valid @RequestBody DepositRequest body) {
    return wallets.withOwn(
        caller,
        wallet -> {
          Money amount = new Money(body.amountMinor(), body.currency());
          return Answers.to(
              transfers.deposit(new DepositCommand(caller.id(), key, wallet, amount)),
              Completed.class,
              done -> new DepositReceipt(done.amount().minorUnits(), done.amount().currency()));
        });
  }
}
