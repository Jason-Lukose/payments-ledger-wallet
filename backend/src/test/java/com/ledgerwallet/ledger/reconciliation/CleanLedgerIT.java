package com.ledgerwallet.ledger.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.HoldService;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.RefundService;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import com.ledgerwallet.ledger.support.OverdueHolds;
import com.ledgerwallet.ledger.support.OwnDatabaseTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/**
 * Reconciliation has nothing to say about what the real services write. {@link ReconciliationIT}
 * uses raw SQL, so it could agree with the checks and still be wrong about the services.
 */
@TestPropertySource(properties = "ledger.transfer-fee=3")
class CleanLedgerIT extends OwnDatabaseTestBase {

  @Autowired AccountService accounts;
  @Autowired TransferService transfers;
  @Autowired HoldService holds;
  @Autowired RefundService refunds;
  @Autowired ReversalService reversals;
  @Autowired ReconciliationService reconciliation;
  @Autowired JdbcClient jdbc;

  private final UUID alice = UUID.randomUUID();
  private final UUID bob = UUID.randomUUID();
  private UUID aliceAccount;
  private UUID bobAccount;

  @Test
  void aLedgerWithEveryOperationInItIsClean() throws Exception {
    aliceAccount = accounts.openAccount(alice, "USD");
    bobAccount = accounts.openAccount(bob, "USD");
    moved(transfers.deposit(new DepositCommand(alice, newKey(), aliceAccount, usd(1_000))));

    // Holds: captured in part, released, expired, overdue but not expired yet, and still active.
    Completed capture = capture(hold(100), 60);
    UUID released = hold(50);
    assertThat(holds.release(new ReleaseHoldCommand(bob, newKey(), released)))
        .isInstanceOf(HoldChanged.class);
    UUID expired = hold(40);
    UUID overdue = hold(30);
    hold(20);
    try (Connection owner =
        DriverManager.getConnection(databaseUrl, "ledger_owner", OWNER_PASSWORD)) {
      OverdueHolds.backdate(owner, expired);
      assertThat(holds.expireOverdue()).isEqualTo(1);
      OverdueHolds.backdate(owner, overdue);
    }

    // Transfers: refunded in two parts, reversed together with its fee, and left alone.
    Completed refunded = transfer(100);
    refund(refunded, 30);
    refund(refunded, 70);
    Completed mistake = transfer(80);
    moved(reverse(mistake.entryId()));
    moved(reverse(mistake.fee().entryId()));
    transfer(10);
    moved(reverse(capture.entryId()));

    // Refusals and replays store or repeat results, and must not confuse the checks.
    assertThat(reverse(refunded.entryId())).isEqualTo(new Rejected(Code.ALREADY_REFUNDED));
    DepositCommand deposit = new DepositCommand(bob, newKey(), bobAccount, usd(5));
    assertThat(transfers.deposit(deposit)).isEqualTo(transfers.deposit(deposit));

    // Proves that the run above really left every kind of row behind.
    assertThat(distinct("SELECT DISTINCT type FROM journal_entries"))
        .containsExactlyInAnyOrder("CAPTURE", "DEPOSIT", "FEE", "REFUND", "REVERSAL", "TRANSFER");
    assertThat(distinct("SELECT DISTINCT status FROM holds"))
        .containsExactlyInAnyOrder("ACTIVE", "CAPTURED", "EXPIRED", "RELEASED");
    ReconciliationReport report = reconciliation.reconcile();
    assertThat(report.isClean()).as(report.toString()).isTrue();
    // 2 deposits, 1 capture, 3 transfers with 3 fees, 2 refunds, 3 reversals.
    assertThat(report.entriesChecked()).isEqualTo(14);
  }

  private UUID hold(long cents) {
    MoneyResult result =
        holds.create(new CreateHoldCommand(alice, newKey(), aliceAccount, bobAccount, usd(cents)));
    assertThat(result).isInstanceOf(HoldChanged.class);
    return ((HoldChanged) result).holdId();
  }

  private Completed capture(UUID hold, long cents) {
    return moved(holds.capture(new CaptureHoldCommand(bob, newKey(), hold, usd(cents))));
  }

  private Completed transfer(long cents) {
    return moved(
        transfers.transfer(
            new TransferCommand(alice, newKey(), aliceAccount, bobAccount, usd(cents))));
  }

  private void refund(Completed transfer, long cents) {
    moved(refunds.refund(new RefundCommand(bob, newKey(), transfer.transferId(), usd(cents))));
  }

  private MoneyResult reverse(UUID entry) {
    return reversals.reverse(new ReversalCommand(UUID.randomUUID(), newKey(), entry));
  }

  private static Completed moved(MoneyResult result) {
    assertThat(result).isInstanceOf(Completed.class);
    return (Completed) result;
  }

  private List<String> distinct(String sql) {
    return jdbc.sql(sql).query(String.class).list();
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  private static String newKey() {
    return UUID.randomUUID().toString();
  }
}
