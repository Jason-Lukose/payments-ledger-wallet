package com.ledgerwallet.ledger.reconciliation;

/**
 * The rules that reconciliation checks one row at a time, each with the query that finds what
 * breaks it. A query returns the ids to report and nothing when the rule holds. The id is a journal
 * entry unless the rule says otherwise.
 *
 * <p>PostgreSQL already refuses many of these. They are checked again in case a constraint or
 * trigger was ever disabled.
 */
public enum Rule {
  /** A transfers row disagrees with its entry's type, accounts, amount or currency. */
  TRANSFER_MISMATCHES_POSTINGS(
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
      """),

  TRANSFER_ENTRY_WITHOUT_TRANSFER(
      """
      SELECT e.id
        FROM journal_entries e
       WHERE e.type = 'TRANSFER'
         AND NOT EXISTS (SELECT 1 FROM transfers t WHERE t.entry_id = e.id)
       ORDER BY e.id
      """),

  // Flip the original's directions; the result must be the reversal's postings, no more, no less.
  // EXCEPT ALL keeps duplicates, so it is run both ways.
  REVERSAL_NOT_MIRROR(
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
      """),

  /** A reversal of a reversal, or of a refund. */
  REVERSAL_OF_IRREVERSIBLE(
      """
      SELECT r.id
        FROM journal_entries r
        JOIN journal_entries original ON original.id = r.reverses_entry_id
       WHERE original.type IN ('REVERSAL', 'REFUND')
       ORDER BY r.id
      """),

  /** A deposit that is not exactly one TEST_FUNDING debit and one customer credit. */
  DEPOSIT_NOT_FROM_FUNDING(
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
      """),

  /** A CAPTURE entry and its CAPTURED hold disagree on accounts or amount, or one is missing. */
  CAPTURE_MISMATCHES_HOLD(
      entriesMatch(
          "CAPTURE",
          """
          SELECT capture_entry_id AS entry_id, payer_account_id AS from_account,
                 payee_account_id AS to_account, captured_minor AS amount_minor, currency
            FROM holds
           WHERE status = 'CAPTURED'
          """)),

  /** The same for a REFUND entry and its refunds row, against the transfer going the other way. */
  REFUND_MISMATCHES_TRANSFER(
      entriesMatch(
          "REFUND",
          """
          SELECT r.entry_id, t.to_account_id AS from_account,
                 t.from_account_id AS to_account, r.amount_minor, r.currency
            FROM refunds r
            LEFT JOIN transfers t ON t.id = r.transfer_id
          """)),

  /** Refunds add up to more than was sent. The id is the transfer's entry. */
  REFUNDS_EXCEED_TRANSFER(
      """
      SELECT t.entry_id
        FROM transfers t
        JOIN refunds r ON r.transfer_id = t.id
       GROUP BY t.id
      HAVING sum(r.amount_minor) > t.amount_minor
       ORDER BY t.entry_id
      """),

  /** Together these return more than was sent. The id is the transfer's entry. */
  TRANSFER_REFUNDED_AND_REVERSED(
      """
      SELECT t.entry_id
        FROM transfers t
       WHERE EXISTS (SELECT 1 FROM refunds r WHERE r.transfer_id = t.id)
         AND EXISTS (SELECT 1 FROM journal_entries e WHERE e.reverses_entry_id = t.entry_id)
       ORDER BY t.entry_id
      """),

  /** A FEE entry that is not a charge from one transfer's sender to FEE_INCOME. */
  // The amount is recorded only in the postings, so this checks just that both sides have the same.
  FEE_MISMATCHES_TRANSFER(
      entriesMatch(
          "FEE",
          """
          SELECT f.entry_id, t.from_account_id AS from_account, income.id AS to_account,
                 (SELECT max(p.amount_minor) FROM postings p WHERE p.entry_id = f.entry_id)
                   AS amount_minor,
                 f.currency
            FROM transfer_fees f
            LEFT JOIN transfers t ON t.id = f.transfer_id
            LEFT JOIN accounts income
              ON income.code = 'FEE_INCOME' AND income.currency = f.currency
          """)),

  /**
   * A stored result says something happened, but names an entry or hold that does not exist, or a
   * fee that is not a FEE entry. The id is the one it names, or the caller's if it names none.
   */
  RESULT_WITHOUT_ENTRY(
      """
      WITH succeeded AS (
        SELECT caller_id,
               CAST(result ->> 'entryId' AS uuid) AS entry_id,
               CAST(result ->> 'feeEntryId' AS uuid) AS fee_entry_id,
               CAST(result ->> 'holdId' AS uuid) AS hold_id
          FROM idempotency_keys
         WHERE result ->> 'code' IS NULL)
      SELECT coalesce(entry_id, hold_id, caller_id) AS id
        FROM succeeded s
       WHERE NOT EXISTS (SELECT 1 FROM journal_entries e WHERE e.id = s.entry_id)
         AND (s.entry_id IS NOT NULL
              OR NOT EXISTS (SELECT 1 FROM holds h WHERE h.id = s.hold_id))
      UNION
      SELECT fee_entry_id
        FROM succeeded s
       WHERE fee_entry_id IS NOT NULL
         AND NOT EXISTS (
               SELECT 1 FROM journal_entries e WHERE e.id = s.fee_entry_id AND e.type = 'FEE')
       ORDER BY id
      """),

  /** A stored result claims the fee of a different transfer. The id is the fee's entry. */
  FEE_CLAIMED_BY_ANOTHER_TRANSFER(
      """
      SELECT f.entry_id
        FROM idempotency_keys k
        JOIN transfer_fees f ON f.entry_id = CAST(k.result ->> 'feeEntryId' AS uuid)
        JOIN transfers t ON t.id = f.transfer_id
       WHERE t.entry_id IS DISTINCT FROM CAST(k.result ->> 'entryId' AS uuid)
       ORDER BY f.entry_id
      """),

  /** An entry that no stored result, or more than one, says it completed. */
  // The claims are listed first and then joined on one plain column. Joining on "entryId OR
  // feeEntryId" would make PostgreSQL compare every entry with every result.
  ENTRY_WITHOUT_ONE_RESULT(
      """
      WITH claims AS (
        SELECT CAST(claim.id AS uuid) AS entry_id
          FROM idempotency_keys k
         CROSS JOIN LATERAL (
                 VALUES (k.result ->> 'entryId'), (k.result ->> 'feeEntryId')) claim (id)
         WHERE k.result ->> 'code' IS NULL AND claim.id IS NOT NULL)
      SELECT e.id
        FROM journal_entries e
        LEFT JOIN claims c ON c.entry_id = e.id
       GROUP BY e.id
      HAVING count(c.entry_id) <> 1
       ORDER BY e.id
      """),

  /**
   * The stored results do not tell the hold's story: one for its creation, one more if it was
   * released, and no others. Nobody requests an expiry, so it has none, and a capture's result
   * names its entry instead. The id is the hold.
   */
  HOLD_WITHOUT_ITS_RESULTS(
      """
      WITH claims AS (
        SELECT CAST(result ->> 'holdId' AS uuid) AS hold_id,
               count(*) FILTER (WHERE result ->> 'holdStatus' = 'ACTIVE') AS created,
               count(*) FILTER (WHERE result ->> 'holdStatus' = 'RELEASED') AS released,
               count(*) AS total
          FROM idempotency_keys
         WHERE result ->> 'code' IS NULL AND result ->> 'entryId' IS NULL
         GROUP BY hold_id)
      SELECT h.id
        FROM holds h
        LEFT JOIN claims c ON c.hold_id = h.id
       WHERE c.created IS DISTINCT FROM 1
          OR c.released <> CASE h.status WHEN 'RELEASED' THEN 1 ELSE 0 END
          OR c.total <> c.created + c.released
       ORDER BY h.id
      """);

  private final String sql;

  Rule(String sql) {
    this.sql = sql;
  }

  String sql() {
    return sql;
  }

  /**
   * Finds entries of this type whose postings are not exactly one debit and one credit, as recorded
   * in another table. {@code records} selects entry_id, from_account, to_account, amount_minor and
   * currency. A record without an entry, or an entry without a record, is found too.
   */
  private static String entriesMatch(String type, String records) {
    return """
    WITH records AS (
    %s),
    expected AS (
      SELECT entry_id, from_account AS account_id, 'DEBIT' AS direction, amount_minor, currency
        FROM records
      UNION ALL
      SELECT entry_id, to_account, 'CREDIT', amount_minor, currency
        FROM records),
    actual AS (
      SELECT p.entry_id, p.account_id, p.direction, p.amount_minor, p.currency
        FROM journal_entries e
        JOIN postings p ON p.entry_id = e.id
       WHERE e.type = '%s')
    SELECT entry_id FROM (TABLE expected EXCEPT ALL TABLE actual) missing
    UNION
    SELECT entry_id FROM (TABLE actual EXCEPT ALL TABLE expected) extra
    ORDER BY entry_id
    """
        .formatted(records, type);
  }
}
