package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
 * record the key, run the work, store the result, commit. Every money operation goes through here.
 * Deadlocked transactions are retried whole (see {@link ConflictRetry}).
 */
@Component
@EnableConfigurationProperties(LedgerProperties.class)
class IdempotentExecutor {

  // 1 to 255 printable ASCII characters. This excludes NUL, which PostgreSQL text cannot hold.
  private static final Pattern VALID_KEY = Pattern.compile("[ -~]{1,255}");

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
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("a money operation must own its transaction");
    }
    byte[] requestHash = hash(operation, fields);

    try {
      return retry.run(
          () -> transaction.execute(status -> once(callerId, key, operation, requestHash, work)));
    } catch (RuntimeException failure) {
      if (LOCK_NOT_AVAILABLE.equals(ConflictRetry.sqlState(failure))) {
        throw new RequestInProgressException(failure);
      }
      throw failure;
    }
  }

  // One attempt, inside one transaction.
  private MoneyResult once(
      UUID callerId, String key, String operation, byte[] requestHash, Supplier<MoneyResult> work) {
    // The third argument makes each setting last only until this transaction ends.
    jdbc.sql(
            """
            SELECT set_config('lock_timeout', :lock, true)
                   || set_config('idle_in_transaction_session_timeout', :idle, true)
            """)
        .param("lock", lockTimeout)
        .param("idle", idleTimeout)
        .query(String.class)
        .single();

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
                         'currency', CAST(:currency AS text))
                 WHERE caller_id = :caller AND idempotency_key = :key
                """)
            .param("caller", callerId)
            .param("key", key);
    // A stored code means rejected; no code means completed.
    var filled =
        switch (result) {
          case Completed done ->
              update
                  .param("code", null)
                  .param("entry", done.entryId())
                  .param("transfer", done.transferId())
                  .param("from", done.fromAccountId())
                  .param("to", done.toAccountId())
                  .param("amount", done.amount().minorUnits())
                  .param("currency", done.amount().currency());
          case Rejected rejected ->
              update
                  .param("code", rejected.code().name())
                  .param("entry", null)
                  .param("transfer", null)
                  .param("from", null)
                  .param("to", null)
                  .param("amount", null)
                  .param("currency", null);
        };
    filled.update();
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
                   result ->> 'currency' AS currency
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
          return new Completed(
              row.getObject("entry_id", UUID.class),
              row.getObject("transfer_id", UUID.class),
              row.getObject("from_id", UUID.class),
              row.getObject("to_id", UUID.class),
              new Money(row.getLong("amount_minor"), row.getString("currency")));
        })
        .single();
  }
}
