package com.ledgerwallet.ledger.reconciliation;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.BalanceDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.CurrencyDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.UnbalancedEntry;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link ReconciliationService#reconcile} when the application starts and then every {@code
 * ledger.reconciliation.interval}, one hour by default, because it reads the whole ledger. {@code
 * ledger.reconciliation.enabled=false} turns it off.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.reconciliation.enabled", matchIfMissing = true)
class ReconciliationSchedule {

  private static final Logger LOG = LoggerFactory.getLogger(ReconciliationSchedule.class);

  // Enough to start looking. If thousands of rows are wrong, the log should not fill up with them.
  private static final int LISTED = 20;

  private final ReconciliationService service;

  ReconciliationSchedule(ReconciliationService service) {
    this.service = service;
  }

  @Scheduled(fixedDelayString = "${ledger.reconciliation.interval:1h}")
  void run() {
    ReconciliationReport report = service.reconcile();
    if (report.isClean()) {
      return;
    }
    // Nobody reads the report itself, so say where to look. Ids only: amounts are never logged.
    LOG.error(
        "The ledger does not add up. Up to {} of each kind: accounts with a wrong balance {},"
            + " accounts with a wrong held amount {}, currencies {}, unbalanced entries {},"
            + " broken rules {}",
        LISTED,
        first(report.balanceDifferences(), BalanceDifference::accountId),
        first(report.heldDifferences(), BalanceDifference::accountId),
        first(report.currencyDifferences(), CurrencyDifference::currency),
        first(report.unbalancedEntries(), UnbalancedEntry::entryId),
        first(report.ruleViolations(), violation -> violation.rule() + " " + violation.id()));
  }

  private static <T> List<?> first(List<T> differences, Function<T, ?> name) {
    return differences.stream().limit(LISTED).map(name).toList();
  }
}
