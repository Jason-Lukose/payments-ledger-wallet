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
    List<CurrencyDifference> currencyDifferences,
    List<UnbalancedEntry> unbalancedEntries,
    List<RuleViolation> ruleViolations) {

  public boolean isClean() {
    return balanceDifferences.isEmpty()
        && currencyDifferences.isEmpty()
        && unbalancedEntries.isEmpty()
        && ruleViolations.isEmpty();
  }

  /**
   * An account whose stored balance is not credits minus debits of its postings. {@code stored} is
   * null when the account has no balance row, which is a difference even with no postings.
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

  /** An entry that breaks a rule the database does not enforce. */
  public record RuleViolation(Rule rule, UUID entryId) {}

  public enum Rule {
    /** A transfers row disagrees with its entry's type, accounts, amount or currency. */
    TRANSFER_MISMATCHES_POSTINGS,
    TRANSFER_ENTRY_WITHOUT_TRANSFER,
    REVERSAL_NOT_MIRROR,
    REVERSAL_OF_REVERSAL,
    /** A deposit that is not exactly one TEST_FUNDING debit and one customer credit. */
    DEPOSIT_NOT_FROM_FUNDING,
    /** A stored result says money moved, but names an entry that does not exist. */
    RESULT_WITHOUT_ENTRY,
    /** An entry that no stored result, or more than one, says it completed. */
    ENTRY_WITHOUT_ONE_RESULT
  }
}
