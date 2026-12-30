package com.ledgerwallet.ledger.demo;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport;
import com.ledgerwallet.ledger.reconciliation.ReconciliationService;
import com.ledgerwallet.ledger.service.AccountService;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.ReversalService;
import com.ledgerwallet.ledger.service.TransferCommand;
import com.ledgerwallet.ledger.service.TransferService;
import java.util.UUID;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * The story behind {@code make run}: a payment is sent twice and moves money once. Runs only with
 * the {@code demo} profile, and uses new accounts each time. Any surprise makes it exit with an
 * error, so the script cannot print a happy ending that did not happen.
 */
@Component
@Profile("demo")
class DemoRunner implements CommandLineRunner {

  private final AccountService accounts;
  private final TransferService transfers;
  private final ReversalService reversals;
  private final ReconciliationService reconciliation;

  DemoRunner(
      AccountService accounts,
      TransferService transfers,
      ReversalService reversals,
      ReconciliationService reconciliation) {
    this.accounts = accounts;
    this.transfers = transfers;
    this.reversals = reversals;
    this.reconciliation = reconciliation;
  }

  @Override
  public void run(String... args) {
    UUID alice = UUID.randomUUID();
    UUID bob = UUID.randomUUID();
    UUID operator = UUID.randomUUID();
    UUID aliceAccount = accounts.openAccount(alice, "USD");
    UUID bobAccount = accounts.openAccount(bob, "USD");

    say("Amounts are US cents of test money.");
    transfers.deposit(new DepositCommand(alice, newKey(), aliceAccount, usd(10_000)));
    show("Alice deposits 10000", alice, aliceAccount, bob, bobAccount);

    TransferCommand payment =
        new TransferCommand(alice, newKey(), aliceAccount, bobAccount, usd(2_500));
    MoneyResult first = transfers.transfer(payment);
    show("Alice sends Bob 2500", alice, aliceAccount, bob, bobAccount);

    MoneyResult second = transfers.transfer(payment);
    check(second.equals(first), "the duplicate returned a different result");
    check(balance(alice, aliceAccount) == 7_500, "the duplicate changed Alice's balance");
    check(balance(bob, bobAccount) == 2_500, "the duplicate changed Bob's balance");
    show("The same request arrives again", alice, aliceAccount, bob, bobAccount);
    say("    first result:  entry " + entryOf(first));
    say("    second result: entry " + entryOf(second) + " (the original, no money moved)");

    MoneyResult reversal =
        reversals.reverse(new ReversalCommand(operator, newKey(), entryOf(first)));
    check(reversal instanceof Completed, "the reversal was refused: " + reversal);
    check(balance(alice, aliceAccount) == 10_000, "the reversal did not repay Alice");
    check(balance(bob, bobAccount) == 0, "the reversal did not debit Bob");
    show("The transfer is reversed", alice, aliceAccount, bob, bobAccount);

    ReconciliationReport report = reconciliation.reconcile();
    check(report.isClean(), "reconciliation found differences: " + report);
    say(
        "Reconciliation: %d accounts and %d entries checked, 0 differences."
            .formatted(report.accountsChecked(), report.entriesChecked()));
  }

  private void show(String step, UUID alice, UUID aliceAccount, UUID bob, UUID bobAccount) {
    say(
        "%-32s Alice %6d   Bob %6d"
            .formatted(step, balance(alice, aliceAccount), balance(bob, bobAccount)));
  }

  private long balance(UUID owner, UUID account) {
    return accounts.balance(owner, account).orElseThrow().minorUnits();
  }

  private static UUID entryOf(MoneyResult result) {
    check(result instanceof Completed, "expected money to move, but got " + result);
    return ((Completed) result).entryId();
  }

  private static Money usd(long cents) {
    return new Money(cents, "USD");
  }

  private static String newKey() {
    return UUID.randomUUID().toString();
  }

  private static void check(boolean condition, String problem) {
    if (!condition) {
      throw new IllegalStateException(problem);
    }
  }

  private static void say(String line) {
    System.out.println(line);
  }
}
