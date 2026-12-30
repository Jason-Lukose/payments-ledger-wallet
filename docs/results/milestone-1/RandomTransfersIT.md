# RandomTransfersIT

Critical test 14: 1,000 random transfers among 20 accounts on 16 threads, with opposite-direction pairs queued side by side. A second method checks that balance rows are locked in account-id order.

Seed: 20261229 by default. `MAVEN_ARGS=-Dledger.test.seed=42 make test T=RandomTransfersIT` was also run at `6db5032` (before the lock-order method was added); it printed `RandomTransfersIT seed: 42`, completed 857, refused 143, and passed. The seed fixes the requests, not the thread interleaving, so the completed and refused counts vary between runs.

Deadlock retries are off in this class (`ledger.retry.max-attempts=1`).

- Date: 2026-12-29
- Commit tested: `3343e00f5e5173553dfb34fdaa3d10b52733d384`
- Command: `make test T=RandomTransfersIT`

## Passing

```text
[INFO] Running com.ledgerwallet.ledger.critical.RandomTransfersIT
RandomTransfersIT seed: 20261229
completed 882, insufficient funds 118
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 4.400 s -- in com.ledgerwallet.ledger.critical.RandomTransfersIT
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  5.482 s
[INFO] Finished at: 2026-12-29T18:42:51-06:00
```

## Failing with the protection removed

Each change was made on its own in a working copy, the class was run, and the change was discarded with `git checkout`. Output is trimmed: stack frames and long lines are cut.

### No `FOR UPDATE`

Requests decide on a stale balance. The `account_balances_not_negative` CHECK is what stops the overdraft, so callers get an exception where they should get `INSUFFICIENT_FUNDS`.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -46,7 +46,6 @@ class Ledger {
               JOIN accounts a ON a.id = b.account_id
              WHERE b.account_id IN (:ids)
              ORDER BY b.account_id
-               FOR UPDATE OF b
             """)
         .param("ids", accountIds)
         .query((row, n) ->
```

```text
RandomTransfersIT seed: 20261229
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.374 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomTransfersIT
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.aThousandConcurrentTransfersKeepEveryBalanceRight -- Time elapsed: 0.925 s <<< FAILURE!
java.lang.AssertionError: 
32 of 1000 tasks failed; first cause: org.postgresql.util.PSQLException: ERROR: new row for relation "account_balances" violates check constraint "account_balances_not_negative"
  Detail: Failing row contains (01a2c463-3dd5-74ba-b637-5b4432b60f6d, USD, f, -146, 2026-12-29 18:39:28.046013-06).
Caused by: org.postgresql.util.PSQLException: ERROR: new row for relation "account_balances" violates check constraint "account_balances_not_negative"
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```

### No `ORDER BY`

The lock-order method failed in all 3 runs made after it was changed to insert rows out of id order. The random storm is not a reliable detector of this removal: across 5 runs with retries off it passed 4 times and failed once with 2 deadlocks (at `90ad578`).

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -45,7 +45,6 @@ class Ledger {
               FROM account_balances b
               JOIN accounts a ON a.id = b.account_id
              WHERE b.account_id IN (:ids)
-             ORDER BY b.account_id
                FOR UPDATE OF b
             """)
         .param("ids", accountIds)
```

```text
RandomTransfersIT seed: 20261229
completed 828, insufficient funds 172
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 8.456 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomTransfersIT
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.balancesAreLockedInIdOrderNotInInsertionOrRequestOrder -- Time elapsed: 5.041 s <<< FAILURE!
java.lang.AssertionError: 
Expecting code to raise a throwable.
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```

### Rows locked one at a time in request order

Opposite-direction transfers deadlock. PostgreSQL takes 1s to detect each one, so the run also hits the 60s limit.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -37,6 +37,12 @@ class Ledger {
    */
   Map<UUID, LockedAccount> lock(Collection<UUID> accountIds) {
     requireTransaction();
+    for (UUID id : accountIds) {
+      jdbc.sql("SELECT 1 FROM account_balances WHERE account_id = :id FOR UPDATE")
+          .param("id", id)
+          .query(Integer.class)
+          .optional();
+    }
     // FOR UPDATE OF b: lock only the balance rows. The accounts table is append-only.
     return jdbc
         .sql(
@@ -45,7 +51,6 @@ class Ledger {
               FROM account_balances b
               JOIN accounts a ON a.id = b.account_id
              WHERE b.account_id IN (:ids)
-             ORDER BY b.account_id
                FOR UPDATE OF b
             """)
         .param("ids", accountIds)
```

```text
RandomTransfersIT seed: 20261229
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 69.33 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomTransfersIT
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.aThousandConcurrentTransfersKeepEveryBalanceRight -- Time elapsed: 62.00 s <<< FAILURE!
java.lang.AssertionError: 
not finished after 60s; 134 tasks had failed; first cause: org.postgresql.util.PSQLException: ERROR: deadlock detected
  Detail: Process 84 waits for ShareLock on transaction 826; blocked by process 85.
Process 85 waits for ShareLock on transaction 825; blocked by process 84.
  Hint: See server log for query details.
  Where: while locking tuple (0,49) in relation "account_balances"
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.balancesAreLockedInIdOrderNotInInsertionOrRequestOrder -- Time elapsed: 5.042 s <<< FAILURE!
java.lang.AssertionError: 
Expecting code to raise a throwable.
Caused by: org.postgresql.util.PSQLException: ERROR: deadlock detected
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```

### Same, with the default deadlock retries turned back on

This shows why retries are off in this class: no request failed, because every deadlock was retried away. Only the time limit and the lock-order method noticed.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -37,6 +37,12 @@ class Ledger {
    */
   Map<UUID, LockedAccount> lock(Collection<UUID> accountIds) {
     requireTransaction();
+    for (UUID id : accountIds) {
+      jdbc.sql("SELECT 1 FROM account_balances WHERE account_id = :id FOR UPDATE")
+          .param("id", id)
+          .query(Integer.class)
+          .optional();
+    }
     // FOR UPDATE OF b: lock only the balance rows. The accounts table is append-only.
     return jdbc
         .sql(
@@ -45,7 +51,6 @@ class Ledger {
               FROM account_balances b
               JOIN accounts a ON a.id = b.account_id
              WHERE b.account_id IN (:ids)
-             ORDER BY b.account_id
                FOR UPDATE OF b
             """)
         .param("ids", accountIds)
diff --git a/backend/src/test/java/com/ledgerwallet/ledger/critical/RandomTransfersIT.java b/backend/src/test/java/com/ledgerwallet/ledger/critical/RandomTransfersIT.java
--- a/backend/src/test/java/com/ledgerwallet/ledger/critical/RandomTransfersIT.java
+++ b/backend/src/test/java/com/ledgerwallet/ledger/critical/RandomTransfersIT.java
@@ -43,7 +43,6 @@ import org.springframework.jdbc.core.simple.JdbcClient;
  * <p>Deadlock retries are turned off here. Locking in account-id order is meant to prevent
  * deadlocks altogether, and the default retries would hide it if that stopped working.
  */
-@SpringBootTest(properties = "ledger.retry.max-attempts=1")
 class RandomTransfersIT extends OwnDatabaseTestBase {
 
   private static final long DEFAULT_SEED = 20_261_229L;
```

```text
RandomTransfersIT seed: 20261229
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 70.21 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomTransfersIT
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.aThousandConcurrentTransfersKeepEveryBalanceRight -- Time elapsed: 62.18 s <<< FAILURE!
java.lang.AssertionError: not finished after 60s; 0 tasks had failed; first cause: null
[ERROR] com.ledgerwallet.ledger.critical.RandomTransfersIT.balancesAreLockedInIdOrderNotInInsertionOrRequestOrder -- Time elapsed: 5.043 s <<< FAILURE!
java.lang.AssertionError: 
Expecting code to raise a throwable.
[ERROR] Tests run: 2, Failures: 2, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```

## A weakness found and fixed

The first version had only the random storm, and removing `ORDER BY` passed it. Without the clause the plan is a bitmap heap scan, which returns rows in insertion order (updates that stay on the page keep the original index slot). That is normally id order too, and the same for both directions. The added method inserts the higher id first, then checks from outside that the lower id is already locked while the transfer waits for the higher one. It depends on the planner not using an ordered index scan; if it did, removing `ORDER BY` would pass, and the behaviour would still be correct.
