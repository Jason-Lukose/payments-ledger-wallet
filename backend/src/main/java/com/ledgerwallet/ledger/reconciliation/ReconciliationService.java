package com.ledgerwallet.ledger.reconciliation;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.BalanceDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.CurrencyDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.RuleViolation;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.UnbalancedEntry;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The reconciliation job: recomputes the ledger from its postings and reports what disagrees. It
 * only reads. Nothing is ever corrected automatically, because a difference means a bug or
 * tampering that a person has to look into.
 *
 * <p>{@link ReconciliationSchedule} runs it.
 */
@Service
public class ReconciliationService {

  private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

  // An account without a balance row is listed even if its postings add up to zero.
  private static final String BALANCE_DIFFERENCES =
      """
      SELECT a.id, a.currency, b.balance_minor::numeric AS stored, coalesce(p.net, 0) AS recomputed
        FROM accounts a
        LEFT JOIN account_balances b ON b.account_id = a.id
        LEFT JOIN (
          SELECT account_id,
                 sum(CASE direction WHEN 'CREDIT' THEN amount_minor ELSE -amount_minor END) AS net
            FROM postings
           GROUP BY account_id) p ON p.account_id = a.id
       WHERE b.account_id IS NULL OR b.balance_minor <> coalesce(p.net, 0)
       ORDER BY a.id
      """;

  // An overdue hold that is still ACTIVE is still held: the expiry job has just not run yet.
  private static final String HELD_DIFFERENCES =
      """
      SELECT a.id, a.currency, b.held_minor::numeric AS stored, coalesce(h.held, 0) AS recomputed
        FROM accounts a
        LEFT JOIN account_balances b ON b.account_id = a.id
        LEFT JOIN (
          SELECT payer_account_id, sum(amount_minor) AS held
            FROM holds
           WHERE status = 'ACTIVE'
           GROUP BY payer_account_id) h ON h.payer_account_id = a.id
       WHERE coalesce(b.held_minor, 0) <> coalesce(h.held, 0)
       ORDER BY a.id
      """;

  // sum(bigint) is numeric in PostgreSQL, so these totals cannot overflow.
  private static final String CURRENCY_DIFFERENCES =
      """
      SELECT currency,
             coalesce(p.debits, 0) AS debits,
             coalesce(p.credits, 0) AS credits,
             coalesce(b.stored, 0) AS stored
        FROM (
          SELECT currency,
                 sum(amount_minor) FILTER (WHERE direction = 'DEBIT') AS debits,
                 sum(amount_minor) FILTER (WHERE direction = 'CREDIT') AS credits
            FROM postings
           GROUP BY currency) p
        FULL JOIN (
          SELECT currency, sum(balance_minor) AS stored
            FROM account_balances
           GROUP BY currency) b USING (currency)
       WHERE coalesce(p.debits, 0) <> coalesce(p.credits, 0) OR coalesce(b.stored, 0) <> 0
       ORDER BY currency
      """;

  // The database checks this at commit. Checked again in case that trigger was ever disabled.
  private static final String UNBALANCED_ENTRIES =
      """
      SELECT e.id,
             count(p.id) AS posting_count,
             coalesce(sum(p.amount_minor) FILTER (WHERE p.direction = 'DEBIT'), 0) AS debits,
             coalesce(sum(p.amount_minor) FILTER (WHERE p.direction = 'CREDIT'), 0) AS credits
        FROM journal_entries e
        LEFT JOIN postings p ON p.entry_id = e.id
       GROUP BY e.id
      HAVING count(p.id) < 2
          OR coalesce(sum(p.amount_minor) FILTER (WHERE p.direction = 'DEBIT'), 0)
             <> coalesce(sum(p.amount_minor) FILTER (WHERE p.direction = 'CREDIT'), 0)
       ORDER BY e.id
      """;

  // Reading the whole ledger may take longer than the 15 seconds that a request may wait for the
  // database. Still a limit, so that a database that hangs can't stop all later runs.
  private static final Duration LONGEST_QUERY = Duration.ofMinutes(10);

  private final JdbcTemplate template;
  private final JdbcClient jdbc;
  private final TransactionTemplate snapshot;

  public ReconciliationService(DataSource dataSource) {
    this.template = new JdbcTemplate(dataSource);
    this.jdbc = JdbcClient.create(template);
    this.snapshot = new TransactionTemplate(new JdbcTransactionManager(dataSource));
    // Every query in the run sees the database as it was at the first one, while transfers go on.
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setReadOnly(true);
    // Never join a caller's transaction: it could have a weaker isolation level.
    snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public ReconciliationReport reconcile() {
    ReconciliationReport report = snapshot.execute(status -> readReport());
    String summary =
        "Reconciliation {}: {} accounts, {} entries; {} balance, {} held, {} currency,"
            + " {} unbalanced entry, {} rule differences";
    Object[] values = {
      report.isClean() ? "clean" : "NOT CLEAN",
      report.accountsChecked(),
      report.entriesChecked(),
      report.balanceDifferences().size(),
      report.heldDifferences().size(),
      report.currencyDifferences().size(),
      report.unbalancedEntries().size(),
      report.ruleViolations().size()
    };
    if (report.isClean()) {
      log.info(summary, values);
    } else {
      log.warn(summary, values);
    }
    return report;
  }

  private ReconciliationReport readReport() {
    allowLongQueries();
    List<CurrencyDifference> currencies =
        jdbc.sql(CURRENCY_DIFFERENCES)
            .query((row, n) ->
                new CurrencyDifference(
                    row.getString("currency"),
                    integer(row, "debits"),
                    integer(row, "credits"),
                    integer(row, "stored")))
            .list();
    List<UnbalancedEntry> unbalanced =
        jdbc.sql(UNBALANCED_ENTRIES)
            .query((row, n) ->
                new UnbalancedEntry(
                    row.getObject("id", UUID.class),
                    row.getLong("posting_count"),
                    integer(row, "debits"),
                    integer(row, "credits")))
            .list();
    List<RuleViolation> violations =
        Arrays.stream(Rule.values()).flatMap(rule -> violations(rule).stream()).toList();
    return new ReconciliationReport(
        count("SELECT count(*) FROM accounts"),
        count("SELECT count(*) FROM journal_entries"),
        balanceDifferences(BALANCE_DIFFERENCES),
        balanceDifferences(HELD_DIFFERENCES),
        currencies,
        unbalanced,
        violations);
  }

  /** On this transaction's connection only. The pool puts the usual limit back afterwards. */
  private void allowLongQueries() {
    template.execute((Connection connection) -> {
      connection.setNetworkTimeout(Runnable::run, (int) LONGEST_QUERY.toMillis());
      return null;
    });
  }

  private List<BalanceDifference> balanceDifferences(String sql) {
    return jdbc.sql(sql)
        .query((row, n) ->
            new BalanceDifference(
                row.getObject("id", UUID.class),
                row.getString("currency"),
                integer(row, "stored"),
                integer(row, "recomputed")))
        .list();
  }

  private List<RuleViolation> violations(Rule rule) {
    return jdbc.sql(rule.sql())
        .query((row, n) -> new RuleViolation(rule, row.getObject(1, UUID.class)))
        .list();
  }

  private long count(String sql) {
    return jdbc.sql(sql).query(Long.class).single();
  }

  /** A numeric column as a whole number, or null. Throws rather than dropping a fraction. */
  private static BigInteger integer(ResultSet row, String column) throws SQLException {
    BigDecimal value = row.getBigDecimal(column);
    return value == null ? null : value.toBigIntegerExact();
  }
}
