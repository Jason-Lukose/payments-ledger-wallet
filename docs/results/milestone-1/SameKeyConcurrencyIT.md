# SameKeyConcurrencyIT

Critical test 13: 100 simultaneous requests with one idempotency key. An outside transaction holds the sender's balance row until all 10 pooled connections are stuck behind it, so the duplicates overlap the first request and do not merely arrive after it.

The default pool was kept (10 connections, 30s to get one, 5s lock timeout). All 100 requests were answered in under 1s in each run, so no request came near a timeout. A timeout would fail the test.

- Date: 2026-12-29
- Commit tested: `112f6dee10a7629d0b90a9041bcc1ea26bb15fde`
- Command: `make test T=SameKeyConcurrencyIT`

## Passing

```text
[INFO] Running com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT
100 requests, pool 10, connection timeout 30000ms: all answered in 354ms
100 requests, pool 10, connection timeout 30000ms: all answered in 39ms
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 3.820 s -- in com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  6.936 s
[INFO] Finished at: 2026-12-29T18:42:45-06:00
```

## Failing with the protection removed

Each change was made on its own in a working copy, the class was run, and the change was discarded with `git checkout`. Output is trimmed: stack frames and long lines are cut.

### No idempotency at all

The money moves 100 times. In the insufficient-funds case the 100 answers stay identical, because the funds check repeats itself; the test catches the removal by checking the stored key.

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
100 requests, pool 10, connection timeout 30000ms: all answered in 538ms
100 requests, pool 10, connection timeout 30000ms: all answered in 34ms
[ERROR] Tests run: 2, Failures: 1, Errors: 1, Skipped: 0, Time elapsed: 3.204 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT
[ERROR] com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT.oneHundredCopiesOfARequestMakeOneTransfer -- Time elapsed: 0.858 s <<< ERROR!
org.springframework.dao.IncorrectResultSizeDataAccessException: Incorrect result size: expected 1, actual 100
[ERROR] com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT.oneHundredCopiesOfAnUnaffordableRequestAreRefusedAlikeAndMoveNothing -- Time elapsed: 0.048 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 
expected: 1L
 but was: 0L
[ERROR] Tests run: 2, Failures: 1, Errors: 1, Skipped: 0
[ERROR] BUILD FAILURE
```

### Key is recorded but a duplicate is not replayed

The database is the layer that catches this one: the trigger that allows a result to be set once (LG004) rejects the duplicate's second write and rolls it back. No money moves twice, but 99 callers get an error.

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
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 3.244 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT
[ERROR] com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT.oneHundredCopiesOfARequestMakeOneTransfer -- Time elapsed: 0.882 s <<< FAILURE!
java.lang.AssertionError: 
99 of 100 tasks failed; first cause: org.postgresql.util.PSQLException: ERROR: an idempotency record only allows setting its result, once
  Where: PL/pgSQL function guard_idempotency_key() line 9 at RAISE
[ERROR] com.ledgerwallet.ledger.critical.SameKeyConcurrencyIT.oneHundredCopiesOfAnUnaffordableRequestAreRefusedAlikeAndMoveNothing -- Time elapsed: 0.058 s <<< FAILURE!
java.lang.AssertionError: 
99 of 100 tasks failed; first cause: org.postgresql.util.PSQLException: ERROR: an idempotency record only allows setting its result, once
  Where: PL/pgSQL function guard_idempotency_key() line 9 at RAISE
Caused by: org.postgresql.util.PSQLException: ERROR: an idempotency record only allows setting its result, once
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```
