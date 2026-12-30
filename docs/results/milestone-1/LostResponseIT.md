# LostResponseIT

Critical test 16: the real COMMIT runs, then the application gets SQLSTATE 08006. The test reads what the database recorded and retries with the same key, on the same services and on a second application context. A third method does the same for a refusal.

The failure is injected by a `DataSource` wrapper around the application's own pool. The network is not actually cut; process death is test 17's job.

- Date: 2026-12-29
- Commit tested: `3343e00f5e5173553dfb34fdaa3d10b52733d384`
- Command: `make test T=LostResponseIT`

## Passing

```text
[INFO] Running com.ledgerwallet.ledger.critical.LostResponseIT
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 4.242 s -- in com.ledgerwallet.ledger.critical.LostResponseIT
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  5.623 s
[INFO] Finished at: 2026-12-29T18:43:05-06:00
```

## Failing with the protection removed

Each change was made on its own in a working copy, the class was run, and the change was discarded with `git checkout`. Output is trimmed: stack frames and long lines are cut.

### Duplicate is not replayed

The write-once trigger (LG004) rolls the retry back, so money still moves once, but the caller never gets the original result.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -107,9 +107,6 @@ class IdempotentExecutor {
             .param("operation", operation)
             .param("hash", requestHash)
             .update();
-    if (inserted == 0) {
-      return replay(callerId, key, operation, requestHash);
-    }
     MoneyResult result = work.get();
     store(callerId, key, result);
     return result;
```

```text
[ERROR] Tests run: 3, Failures: 0, Errors: 3, Skipped: 0, Time elapsed: 3.113 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.LostResponseIT
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aLostRefusalIsStillTheAnswerAfterTheMoneyArrives -- Time elapsed: 0.320 s <<< ERROR!
org.springframework.jdbc.UncategorizedSQLException: 
PreparedStatementCallback; uncategorized SQLException for SQL [UPDATE idempotency_keys
   SET result = jsonb_build_object(
         'code', CAST(? AS text),
         'entryId', CAST(? AS uuid),
         'transferId', CAST(? AS uuid),
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aRetryAfterALostResponseReturnsTheOriginalTransfer -- Time elapsed: 0.017 s <<< ERROR!
org.springframework.jdbc.UncategorizedSQLException: 
PreparedStatementCallback; uncategorized SQLException for SQL [UPDATE idempotency_keys
   SET result = jsonb_build_object(
         'code', CAST(? AS text),
         'entryId', CAST(? AS uuid),
         'transferId', CAST(? AS uuid),
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aRestartedApplicationAnswersTheRetryWithTheOriginalTransfer -- Time elapsed: 0.118 s <<< ERROR!
org.springframework.jdbc.UncategorizedSQLException: 
PreparedStatementCallback; uncategorized SQLException for SQL [UPDATE idempotency_keys
   SET result = jsonb_build_object(
         'code', CAST(? AS text),
         'entryId', CAST(? AS uuid),
         'transferId', CAST(? AS uuid),
Caused by: org.postgresql.util.PSQLException: ERROR: an idempotency record only allows setting its result, once
[ERROR] Tests run: 3, Failures: 0, Errors: 3, Skipped: 0
[ERROR] BUILD FAILURE
```

### No idempotency at all

The retry is a new transfer: money moves twice, and a refused request succeeds once funds arrive.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -93,26 +93,7 @@ class IdempotentExecutor {
         .query(String.class)
         .single();
 
-    // A simultaneous request with the same key waits here until the first one finishes.
-    int inserted =
-        jdbc.sql(
-                """
-                INSERT INTO idempotency_keys
-                  (caller_id, idempotency_key, operation, request_hash)
-                VALUES (:caller, :key, :operation, :hash)
-                ON CONFLICT DO NOTHING
-                """)
-            .param("caller", callerId)
-            .param("key", key)
-            .param("operation", operation)
-            .param("hash", requestHash)
-            .update();
-    if (inserted == 0) {
-      return replay(callerId, key, operation, requestHash);
-    }
-    MoneyResult result = work.get();
-    store(callerId, key, result);
-    return result;
+    return work.get();
   }
 
   /**
```

```text
[ERROR] Tests run: 3, Failures: 3, Errors: 0, Skipped: 0, Time elapsed: 3.215 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.LostResponseIT
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aLostRefusalIsStillTheAnswerAfterTheMoneyArrives -- Time elapsed: 0.349 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 
expected: Rejected[code=INSUFFICIENT_FUNDS]
 but was: Completed[entryId=01a2c466-22f3-7412-926b-6a26a5163a6e, transferId=01a2c466-22f5-7dff-bd07-82ebd0438809, fromAccountId=01a2c466-22cd-768a-b997-b862f86ee526, toAccountId=01a2c466-22e4-7e26-ad6a-e3774a87424e, amount=Money[ ...
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aRetryAfterALostResponseReturnsTheOriginalTransfer -- Time elapsed: 0.026 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 
expected: Completed[entryId=01a2c466-2312-77bf-b3fe-0706488ef6a5, transferId=01a2c466-2314-784d-828c-475a443e2d20, fromAccountId=01a2c466-2309-7a58-a838-f9def17320f7, toAccountId=01a2c466-230f-7d52-ae13-8bd9d0a19a7d, amount=Money[ ...
 but was: Completed[entryId=01a2c466-2318-736e-96c7-c41482e8f92e, transferId=01a2c466-2319-7939-9b7b-2474e8e5262e, fromAccountId=01a2c466-2309-7a58-a838-f9def17320f7, toAccountId=01a2c466-230f-7d52-ae13-8bd9d0a19a7d, amount=Money[ ...
[ERROR] com.ledgerwallet.ledger.critical.LostResponseIT.aRestartedApplicationAnswersTheRetryWithTheOriginalTransfer -- Time elapsed: 0.167 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 
expected: Completed[entryId=01a2c466-232e-7f41-8648-8c3445baebe2, transferId=01a2c466-2331-7188-b045-3370237a5403, fromAccountId=01a2c466-2324-73c0-8dad-6247d90669bf, toAccountId=01a2c466-232a-7bbb-8ff3-7920159fb63f, amount=Money[ ...
 but was: Completed[entryId=01a2c466-23ba-7881-9da5-0db7631eeb4b, transferId=01a2c466-23bd-7de6-acea-21d34303ad0c, fromAccountId=01a2c466-2324-73c0-8dad-6247d90669bf, toAccountId=01a2c466-232a-7bbb-8ff3-7920159fb63f, amount=Money[ ...
[ERROR] Tests run: 3, Failures: 3, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```
