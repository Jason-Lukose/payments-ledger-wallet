package com.ledgerwallet.ledger.reconciliation;

import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.BalanceDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.CurrencyDifference;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.Rule;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.RuleViolation;
import com.ledgerwallet.ledger.reconciliation.ReconciliationReport.UnbalancedEntry;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <p>"Job" here means a method to call. Nothing schedules it yet; {@code make run} calls it at the
 * end of the demo.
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

  // A transfer is exactly two postings: a debit of the sender and a credit of the recipient.
  private static final String TRANSFER_MISMATCHES_POSTINGS =
      """
      SELECT t.entry_id
        FROM transfers t
        LEFT JOIN journal_entries e ON e.id = t.entry_id
       WHERE e.type IS DISTINCT FROM 'TRANSFER'
          OR e.currency IS DISTINCT FROM t.currency
          OR (SELECT count(*) FROM postings p WHERE p.entry_id = t.entry_id) <> 2
          OR NOT EXISTS (
               SELECT 1 FROM postings p
                WHERE p.entry_id = t.entry_id AND p.direction = 'DEBIT'
                  AND p.account_id = t.from_account_id
                  AND p.amount_minor = t.amount_minor AND p.currency = t.currency)
          OR NOT EXISTS (
               SELECT 1 FROM postings p
                WHERE p.entry_id = t.entry_id AND p.direction = 'CREDIT'
                  AND p.account_id = t.to_account_id
                  AND p.amount_minor = t.amount_minor AND p.currency = t.currency)
       ORDER BY t.entry_id
      """;

  private static final String TRANSFER_ENTRY_WITHOUT_TRANSFER =
      """
      SELECT e.id
        FROM journal_entries e
       WHERE e.type = 'TRANSFER'
         AND NOT EXISTS (SELECT 1 FROM transfers t WHERE t.entry_id = e.id)
       ORDER BY e.id
      """;

  // Flip the original's directions; the result must be the reversal's postings, no more, no less.
  // EXCEPT ALL keeps duplicates, so it is run both ways.
  private static final String REVERSAL_NOT_MIRROR =
      """
      WITH flipped AS (
        SELECT r.id AS reversal_id, p.account_id,
               CASE p.direction WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END AS direction,
               p.amount_minor, p.currency
          FROM journal_entries r
          JOIN postings p ON p.entry_id = r.reverses_entry_id
         WHERE r.type = 'REVERSAL'),
      actual AS (
        SELECT r.id AS reversal_id, p.account_id, p.direction, p.amount_minor, p.currency
          FROM journal_entries r
          JOIN postings p ON p.entry_id = r.id
         WHERE r.type = 'REVERSAL')
      SELECT reversal_id FROM (TABLE flipped EXCEPT ALL TABLE actual) missing
      UNION
      SELECT reversal_id FROM (TABLE actual EXCEPT ALL TABLE flipped) extra
      ORDER BY reversal_id
      """;

  private static final String REVERSAL_OF_REVERSAL =
      """
      SELECT r.id
        FROM journal_entries r
        JOIN journal_entries original ON original.id = r.reverses_entry_id
       WHERE original.type = 'REVERSAL'
       ORDER BY r.id
      """;

  private static final String DEPOSIT_NOT_FROM_FUNDING =
      """
      SELECT e.id
        FROM journal_entries e
       WHERE e.type = 'DEPOSIT'
         AND ((SELECT count(*) FROM postings p WHERE p.entry_id = e.id) <> 2
              OR NOT EXISTS (
                   SELECT 1 FROM postings p JOIN accounts a ON a.id = p.account_id
                    WHERE p.entry_id = e.id AND p.direction = 'DEBIT'
                      AND a.code = 'TEST_FUNDING')
              OR NOT EXISTS (
                   SELECT 1 FROM postings p JOIN accounts a ON a.id = p.account_id
                    WHERE p.entry_id = e.id AND p.direction = 'CREDIT'
                      AND a.kind = 'CUSTOMER'))
       ORDER BY e.id
      """;

  // A stored result without a code means "completed".
  private static final String RESULT_WITHOUT_ENTRY =
      """
      SELECT CAST(k.result ->> 'entryId' AS uuid) AS entry_id
        FROM idempotency_keys k
       WHERE k.result ->> 'code' IS NULL
         AND NOT EXISTS (
               SELECT 1 FROM journal_entries e
                WHERE e.id = CAST(k.result ->> 'entryId' AS uuid))
       ORDER BY entry_id
      """;

  private static final String ENTRY_WITHOUT_ONE_RESULT =
      """
      SELECT e.id
        FROM journal_entries e
        LEFT JOIN idempotency_keys k ON CAST(k.result ->> 'entryId' AS uuid) = e.id
       GROUP BY e.id
      HAVING count(k.caller_id) <> 1
       ORDER BY e.id
      """;

  private final JdbcClient jdbc;
  private final TransactionTemplate snapshot;

  public ReconciliationService(DataSource dataSource) {
    this.jdbc = JdbcClient.create(dataSource);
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
        "Reconciliation {}: {} accounts, {} entries; {} balance, {} currency,"
            + " {} unbalanced entry, {} rule differences";
    Object[] values = {
      report.isClean() ? "clean" : "NOT CLEAN",
      report.accountsChecked(),
      report.entriesChecked(),
      report.balanceDifferences().size(),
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
    List<BalanceDifference> balances =
        jdbc.sql(BALANCE_DIFFERENCES)
            .query((row, n) ->
                new BalanceDifference(
                    row.getObject("id", UUID.class),
                    row.getString("currency"),
                    integer(row, "stored"),
                    integer(row, "recomputed")))
            .list();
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
        balances,
        currencies,
        unbalanced,
        violations);
  }

  private List<RuleViolation> violations(Rule rule) {
    String sql =
        switch (rule) {
          case TRANSFER_MISMATCHES_POSTINGS -> TRANSFER_MISMATCHES_POSTINGS;
          case TRANSFER_ENTRY_WITHOUT_TRANSFER -> TRANSFER_ENTRY_WITHOUT_TRANSFER;
          case REVERSAL_NOT_MIRROR -> REVERSAL_NOT_MIRROR;
          case REVERSAL_OF_REVERSAL -> REVERSAL_OF_REVERSAL;
          case DEPOSIT_NOT_FROM_FUNDING -> DEPOSIT_NOT_FROM_FUNDING;
          case RESULT_WITHOUT_ENTRY -> RESULT_WITHOUT_ENTRY;
          case ENTRY_WITHOUT_ONE_RESULT -> ENTRY_WITHOUT_ONE_RESULT;
        };
    return jdbc.sql(sql)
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
