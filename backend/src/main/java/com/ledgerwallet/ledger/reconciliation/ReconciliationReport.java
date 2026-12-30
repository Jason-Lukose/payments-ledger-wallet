package com.ledgerwallet.ledger.reconciliation;

import java.math.BigInteger;
import java.util.List;
import java.util.UUID;

/**
 * What one reconciliation run saw. Amounts are in minor units and use {@code BigInteger}, so a
 * total too large for a {@code long} is reported as it is and cannot wrap around.
 *
 * <p>Check the two counts as well as {@link #isClean()}: a run over an empty database is clean too.
 */
public record ReconciliationReport(
    long accountsChecked,
    long entriesChecked,
    List<BalanceDifference> balanceDifferences,
    List<BalanceDifference> heldDifferences,
    List<CurrencyDifference> currencyDifferences,
    List<UnbalancedEntry> unbalancedEntries,
    List<RuleViolation> ruleViolations) {

  public boolean isClean() {
    return balanceDifferences.isEmpty()
        && heldDifferences.isEmpty()
        && currencyDifferences.isEmpty()
        && unbalancedEntries.isEmpty()
        && ruleViolations.isEmpty();
  }

  /**
   * In {@code balanceDifferences}, an account whose stored balance is not credits minus debits of
   * its postings. In {@code heldDifferences}, one whose stored held amount is not the sum of its
   * ACTIVE holds as payer. {@code stored} is null when the account has no balance row, which is a
   * balance difference even with no postings.
   */
  public record BalanceDifference(
      UUID accountId, String currency, BigInteger stored, BigInteger recomputed) {

    /** Stored minus recomputed. A missing balance row counts as zero. */
    public BigInteger difference() {
      return (stored == null ? BigInteger.ZERO : stored).subtract(recomputed);
    }
  }

  /** A currency where debits differ from credits, or stored balances do not sum to zero. */
  public record CurrencyDifference(
      String currency, BigInteger debits, BigInteger credits, BigInteger storedBalanceSum) {}

  /** An entry with fewer than two postings, or with debits that differ from credits. */
  public record UnbalancedEntry(
      UUID entryId, long postingCount, BigInteger debits, BigInteger credits) {}

  /** A row that breaks a rule. {@link Rule} says what the id is; mostly it is a journal entry. */
  public record RuleViolation(Rule rule, UUID id) {}
}
