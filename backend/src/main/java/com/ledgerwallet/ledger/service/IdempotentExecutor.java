package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Fee;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a money operation at most once per caller and idempotency key, in one database transaction:
 * record the key, run the work, store the result, commit. Every requested money operation goes
 * through here. Deadlocked transactions are retried whole (see {@link ConflictRetry}).
 */
@Component
@EnableConfigurationProperties(LedgerProperties.class)
class IdempotentExecutor {

  // 1 to 255 printable ASCII characters. This excludes NUL, which PostgreSQL text cannot hold.
  private static final Pattern VALID_KEY = Pattern.compile("[ -~]{1,255}");

  private static final List<String> RESULT_VALUES =
      List.of(
          "code",
          "entry",
          "transfer",
          "from",
          "to",
          "amount",
          "currency",
          "feeEntry",
          "fee",
          "hold",
          "holdStatus",
          "expires");

  private static final String LOCK_NOT_AVAILABLE = "55P03";

  private final JdbcClient jdbc;
  private final TransactionTemplate transaction;
  private final ConflictRetry retry;
  private final String lockTimeout;
  private final String idleTimeout;

  IdempotentExecutor(
      JdbcClient jdbc, PlatformTransactionManager transactionManager, LedgerProperties properties) {
    this.jdbc = jdbc;
    this.retry = new ConflictRetry(properties.retry());
    this.lockTimeout = properties.lockTimeout().toMillis() + "ms";
    this.idleTimeout = properties.idleTimeout().toMillis() + "ms";
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /**
   * {@code fields} are every value that defines the request, always in the same order for one
   * operation. {@code work} runs inside the transaction; it must decide any rejection before it
   * writes, because a returned rejection is committed.
   *
   * @throws IllegalArgumentException if the key is malformed; nothing is stored
   * @throws RequestInProgressException if a lock wait timed out; nothing is stored
   */
  MoneyResult execute(
      UUID callerId,
      String key,
      String operation,
      List<String> fields,
      Supplier<MoneyResult> work) {
    if (key == null || key.isBlank() || !VALID_KEY.matcher(key).matches()) {
      // The key itself is left out of the message, so it cannot end up in a log.
      throw new IllegalArgumentException(
          "an idempotency key is 1 to 255 printable ASCII characters and not blank");
    }
    byte[] requestHash = hash(operation, fields);

    try {
      return inTransaction(() -> once(callerId, key, operation, requestHash, work));
    } catch (RuntimeException failure) {
      if (LOCK_NOT_AVAILABLE.equals(ConflictRetry.sqlState(failure))) {
        throw new RequestInProgressException(failure);
      }
      throw failure;
    }
  }

  /**
   * Runs the work in one transaction, with the same limits and retries as a request but no key.
   * Only for work that nobody requested, and that is harmless to repeat: expiring holds.
   */
  <T> T inTransaction(Supplier<T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a money operation must own its transaction");
    }
    return retry.run(() ->
        transaction.execute(status -> {
          limitWaits();
          return work.get();
        }));
  }

  // The third argument makes each setting last only until this transaction ends.
  private void limitWaits() {
    jdbc.sql(
            """
            SELECT set_config('lock_timeout', :lock, true)
                   || set_config('idle_in_transaction_session_timeout', :idle, true)
            """)
        .param("lock", lockTimeout)
        .param("idle", idleTimeout)
        .query(String.class)
        .single();
  }

  // One attempt, inside one transaction.
  private MoneyResult once(
      UUID callerId, String key, String operation, byte[] requestHash, Supplier<MoneyResult> work) {
    // A simultaneous request with the same key waits here until the first one finishes.
    int inserted =
        jdbc.sql(
                """
                INSERT INTO idempotency_keys
                  (caller_id, idempotency_key, operation, request_hash)
                VALUES (:caller, :key, :operation, :hash)
                ON CONFLICT DO NOTHING
                """)
            .param("caller", callerId)
            .param("key", key)
            .param("operation", operation)
            .param("hash", requestHash)
            .update();
    if (inserted == 0) {
      return replay(callerId, key, operation, requestHash);
    }
    MoneyResult result = work.get();
    store(callerId, key, result);
    return result;
  }

  /**
   * SHA-256 over the operation and fields. Each part is preceded by its length, so two different
   * lists can never produce the same bytes (as "ab","c" and "a","bc" would if simply joined).
   */
  static byte[] hash(String operation, List<String> fields) {
    try {
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      add(sha256, operation);
      fields.forEach(field -> add(sha256, field));
      return sha256.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every Java runtime provides SHA-256", e);
    }
  }

  private static void add(MessageDigest digest, String part) {
    byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  /**
   * A stored code means rejected; no code means it succeeded. A success that moved money names its
   * entry, and its fee's entry if there was one. A created or released hold has no entry and names
   * the hold instead. Results stored by Milestone 1 lack the last five keys, which read as null.
   */
  private void store(UUID callerId, String key, MoneyResult result) {
    var update =
        jdbc.sql(
                """
                UPDATE idempotency_keys
                   SET result = jsonb_build_object(
                         'code', CAST(:code AS text),
                         'entryId', CAST(:entry AS uuid),
                         'transferId', CAST(:transfer AS uuid),
                         'fromAccountId', CAST(:from AS uuid),
                         'toAccountId', CAST(:to AS uuid),
                         'amountMinor', CAST(:amount AS bigint),
                         'currency', CAST(:currency AS text),
                         'feeEntryId', CAST(:feeEntry AS uuid),
                         'feeMinor', CAST(:fee AS bigint),
                         'holdId', CAST(:hold AS uuid),
                         'holdStatus', CAST(:holdStatus AS text),
                         'expiresAt', CAST(:expires AS timestamptz))
                 WHERE caller_id = :caller AND idempotency_key = :key
                """)
            .param("caller", callerId)
            .param("key", key);
    // Every value starts as null; each kind of result then sets the ones it has.
    for (String name : RESULT_VALUES) {
      update = update.param(name, null);
    }
    switch (result) {
      case Completed done -> {
        update
            .param("entry", done.entryId())
            .param("transfer", done.transferId())
            .param("from", done.fromAccountId())
            .param("to", done.toAccountId())
            .param("amount", done.amount().minorUnits())
            .param("currency", done.amount().currency());
        if (done.fee() != null) {
          update
              .param("feeEntry", done.fee().entryId())
              .param("fee", done.fee().amount().minorUnits());
        }
      }
      case HoldChanged hold ->
          update
              .param("hold", hold.holdId())
              .param("holdStatus", hold.status().name())
              .param("from", hold.payerAccountId())
              .param("to", hold.payeeAccountId())
              .param("amount", hold.amount().minorUnits())
              .param("currency", hold.amount().currency())
              .param("expires", hold.expiresAt().atOffset(ZoneOffset.UTC));
      case Rejected rejected -> update.param("code", rejected.code().name());
    }
    update.update();
  }

  private MoneyResult replay(UUID callerId, String key, String operation, byte[] requestHash) {
    return jdbc.sql(
            """
            SELECT operation,
                   request_hash,
                   result ->> 'code' AS code,
                   CAST(result ->> 'entryId' AS uuid) AS entry_id,
                   CAST(result ->> 'transferId' AS uuid) AS transfer_id,
                   CAST(result ->> 'fromAccountId' AS uuid) AS from_id,
                   CAST(result ->> 'toAccountId' AS uuid) AS to_id,
                   CAST(result ->> 'amountMinor' AS bigint) AS amount_minor,
                   result ->> 'currency' AS currency,
                   CAST(result ->> 'feeEntryId' AS uuid) AS fee_entry_id,
                   CAST(result ->> 'feeMinor' AS bigint) AS fee_minor,
                   CAST(result ->> 'holdId' AS uuid) AS hold_id,
                   result ->> 'holdStatus' AS hold_status,
                   CAST(result ->> 'expiresAt' AS timestamptz) AS expires_at
              FROM idempotency_keys
             WHERE caller_id = :caller AND idempotency_key = :key
            """)
        .param("caller", callerId)
        .param("key", key)
        .<MoneyResult>query((row, n) -> {
          if (!row.getString("operation").equals(operation)
              || !Arrays.equals(row.getBytes("request_hash"), requestHash)) {
            return new Rejected(Code.IDEMPOTENCY_KEY_REUSED);
          }
          String code = row.getString("code");
          if (code != null) {
            return new Rejected(Code.valueOf(code));
          }
          return succeeded(row);
        })
        .single();
  }

  private static MoneyResult succeeded(ResultSet row) throws SQLException {
    UUID from = row.getObject("from_id", UUID.class);
    UUID to = row.getObject("to_id", UUID.class);
    String currency = row.getString("currency");
    Money amount = new Money(row.getLong("amount_minor"), currency);

    UUID holdId = row.getObject("hold_id", UUID.class);
    if (holdId != null) {
      return new HoldChanged(
          holdId,
          HoldStatus.valueOf(row.getString("hold_status")),
          from,
          to,
          amount,
          row.getObject("expires_at", OffsetDateTime.class).toInstant());
    }
    UUID feeEntryId = row.getObject("fee_entry_id", UUID.class);
    Fee fee =
        feeEntryId == null
            ? null
            : new Fee(feeEntryId, new Money(row.getLong("fee_minor"), currency));
    return new Completed(
        row.getObject("entry_id", UUID.class),
        row.getObject("transfer_id", UUID.class),
        from,
        to,
        amount,
        fee);
  }
}
