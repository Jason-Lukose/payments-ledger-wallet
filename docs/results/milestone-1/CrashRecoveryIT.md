# CrashRecoveryIT: a killed process leaves a transfer whole or absent

- Date: 2026-12-29
- Commit: `a3f8ed7`
- Command: `make test T=CrashRecoveryIT`
- Environment: macOS (Apple silicon), Java 25.0.5, PostgreSQL 18.7 in Docker 29.6.1
- Covers: PLAN.md task 17

## What happens

The test starts a second Java process that boots the real application against the test class's own
database and performs one transfer. A wrapper around its DataSource (test code only) says on stdout
where it is. The parent kills it with SIGKILL and checks exit code 137. It then waits until
`pg_stat_activity` shows none of that process's connections, and requires that the idempotency
record with its result, the journal entry, both postings, both balances and the transfer row are
either all there or all absent. It sends the same command with the same key again, requires exactly
one transfer and the same ids as any committed original, and reconciles. The last check reconciles
the whole ledger and counts entries: one deposit and one transfer for each of the 27 kills.

## What each crash point proves

| Point | Where the process was, as PostgreSQL reported it before the kill | Required outcome |
|---|---|---|
| `AFTER_IDEMPOTENCY_INSERT` | idle in transaction after the key insert | nothing |
| `AFTER_ENTRY_INSERT` | idle in transaction after the entry insert | nothing |
| `AFTER_POSTINGS` | idle in transaction after the second posting | nothing |
| `AFTER_BALANCE_UPDATES` | idle in transaction after the balance updates, no transfer row yet | nothing |
| `BEFORE_COMMIT` | idle in transaction after storing the result, COMMIT not sent | nothing |
| `DURING_COMMIT` | `active`, executing COMMIT, waiting inside it; process confirmed dead before the commit was allowed to finish | everything |
| `AROUND_COMMIT` (20 rounds) | not observed: the kill races the COMMIT | nothing or everything |
| `AFTER_COMMIT` | `commit()` returned, the service had not returned to its caller | everything |

### How far "during commit" goes

`DURING_COMMIT` is deterministic. The test adds a deferred trigger, in its own database only and
only for this scenario's sender, that waits on an advisory lock the parent holds. The COMMIT is then
really running in PostgreSQL when the process dies, and nothing is visible yet. PostgreSQL does not
notice that the client is gone; once released it finishes the commit. That shows a client dying
after it has sent COMMIT can still have paid, so a retry has to find the stored result. It holds the
server in the deferred-trigger phase of COMMIT only. It does not stop it between writing the commit
record and flushing it, or while sending the reply.

`AROUND_COMMIT` uses no trigger. Each round draws an offset between -1500 and +1500 microseconds:
below zero the child pauses that long before sending COMMIT, above zero the parent pauses that long
before killing. Where a kill really lands depends on scheduling, so a seed does not reproduce a run,
and the test does not require both outcomes to occur. Outcomes seen in five runs in a row
(nothing / everything): 11 / 9, 7 / 13, 13 / 7, 9 / 11, 11 / 9.

## Passing output

The rounds of `AROUND_COMMIT` are cut to the first six; the tally of all 20 in this run was
10 nothing, 10 everything, 0 partial.

```text
CrashRecoveryIT seed 56126055609541
CrashRecoveryIT AFTER_POSTINGS             offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT BEFORE_COMMIT              offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_ENTRY_INSERT         offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT DURING_COMMIT              offset=   +0us exit=137 after-kill=EVERYTHING
CrashRecoveryIT AROUND_COMMIT round 1      offset=-1183us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_IDEMPOTENCY_INSERT   offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 2      offset= -940us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 3      offset= -474us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 4      offset= +229us exit=137 after-kill=EVERYTHING
CrashRecoveryIT AROUND_COMMIT round 5      offset= -435us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_BALANCE_UPDATES      offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 6      offset=+1472us exit=137 after-kill=EVERYTHING
CrashRecoveryIT AFTER_COMMIT               offset=   +0us exit=137 after-kill=EVERYTHING
[INFO] Tests run: 28, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

Five consecutive runs before this one also passed, each about 11 s wall clock for the whole command
including the build check. The test class itself takes about 7 s. The full `make test` passed 178
of 178.

## It fails when atomicity is removed

Each change was made temporarily in a git worktree, run, and reverted with `git restore`. None is
committed.

### 1. The money moves in a transaction of its own

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -110,7 +110,9 @@ class IdempotentExecutor {
     if (inserted == 0) {
       return replay(callerId, key, operation, requestHash);
     }
-    MoneyResult result = work.get();
+    TransactionTemplate separate = new TransactionTemplate(transaction.getTransactionManager());
+    separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
+    MoneyResult result = separate.execute(status -> work.get());
     store(callerId, key, result);
     return result;
   }
```

The money commits before the key does. The kills after that first commit leave a paid transfer with
no idempotency record, so a retry would pay again. `AROUND_COMMIT`: 10 nothing,
0 everything, 10 partial.

```text
CrashRecoveryIT seed 56038217641250
CrashRecoveryIT AFTER_BALANCE_UPDATES      offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_IDEMPOTENCY_INSERT   offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT DURING_COMMIT              offset=   +0us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[01a2c45e.. ...
CrashRecoveryIT AFTER_POSTINGS             offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 1      offset=  -76us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[01a2c45e.. ...
CrashRecoveryIT AROUND_COMMIT round 2      offset=+1159us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[01a2c45e.. ...
CrashRecoveryIT BEFORE_COMMIT              offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_ENTRY_INSERT         offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 3      offset=-1424us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 4      offset= -906us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_COMMIT               offset=   +0us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[01a2c45e.. ...
[ERROR] Tests run: 28, Failures: 1, Errors: 13, Skipped: 0
[ERROR] BUILD FAILURE
```

Reconciliation does **not** see this one: every entry is balanced and every balance matches its
postings. In this run the final check got past `isClean()` and failed only on the entry count
(expected 54L, but was: 53L). The per-transfer all-or-nothing check is what
catches it. `BEFORE_COMMIT` kills at the first COMMIT, which here is the inner one, so it leaves
nothing behind; it fails because PostgreSQL's last statement is not the one that point expects.

### 2. The entry and postings commit separately from the balances

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -24,6 +24,9 @@ class Ledger {
 
   private final JdbcClient jdbc;
 
+  @org.springframework.beans.factory.annotation.Autowired
+  private org.springframework.transaction.PlatformTransactionManager transactionManager;
+
   Ledger(JdbcClient jdbc) {
     this.jdbc = jdbc;
   }
@@ -73,7 +76,12 @@ class Ledger {
       account.balance().plus(change); // throws ArithmeticException on overflow
     });
 
-    UUID entryId =
+    var separate =
+        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
+    separate.setPropagationBehavior(
+        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
+    UUID entryId = separate.execute(status -> {
+    UUID id =
         jdbc.sql(
                 """
                 INSERT INTO journal_entries (type, currency, reverses_entry_id)
@@ -92,7 +100,7 @@ class Ledger {
               INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency)
               VALUES (:entry, :account, :direction, :amount, :currency)
               """)
-          .param("entry", entryId)
+          .param("entry", id)
           .param("account", posting.accountId())
           .param("direction", posting.direction().name())
           .param("amount", posting.amount().minorUnits())
@@ -100,6 +108,9 @@ class Ledger {
           .update();
     }
 
+    return id;
+    });
+
     changes.forEach((accountId, change) ->
         jdbc.sql(
                 """
```

`AROUND_COMMIT`: 13 nothing, 0 everything, 7 partial.

```text
CrashRecoveryIT seed 56052173302833
CrashRecoveryIT AFTER_POSTINGS             offset=   +0us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[], fromBal ...
CrashRecoveryIT BEFORE_COMMIT              offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_IDEMPOTENCY_INSERT   offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 1      offset= +486us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[], fromBal ...
CrashRecoveryIT AFTER_BALANCE_UPDATES      offset=   +0us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[], fromBal ...
CrashRecoveryIT AROUND_COMMIT round 2      offset= -726us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 3      offset= -648us exit=137 after-kill=NOTHING
CrashRecoveryIT AFTER_ENTRY_INSERT         offset=   +0us exit=137 after-kill=NOTHING
CrashRecoveryIT AROUND_COMMIT round 4      offset=+1130us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[], fromBal ...
CrashRecoveryIT AFTER_COMMIT               offset=   +0us exit=137 after-kill=PARTIAL Footprint[storedResults=[], entries=[01a2c45e...], postings=2, transfers=[], fromBal ...
[ERROR] Tests run: 28, Failures: 1, Errors: 27, Skipped: 0
[ERROR] BUILD FAILURE
```

Here reconciliation also reports the stored balances as wrong:

```text
org.opentest4j.AssertionFailedError: [ReconciliationReport[accountsChecked=55, entriesChecked=29, balanceDifferences=[BalanceDifference[accountId=01a2c45e..., currency=USD, stored=1000, recomputed=750], BalanceDifference[accountId ...
```

### 3. No transaction at all (autocommit per statement)

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -74,8 +74,7 @@ class IdempotentExecutor {
     byte[] requestHash = hash(operation, fields);
 
     try {
-      return retry.run(
-          () -> transaction.execute(status -> once(callerId, key, operation, requestHash, work)));
+      return retry.run(() -> once(callerId, key, operation, requestHash, work));
     } catch (RuntimeException failure) {
       if (LOCK_NOT_AVAILABLE.equals(ConflictRetry.sqlState(failure))) {
         throw new RequestInProgressException(failure);
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/Ledger.java
@@ -36,7 +36,6 @@ class Ledger {
    * <p>Ask for every account at once. A second call for further accounts would break the order.
    */
   Map<UUID, LockedAccount> lock(Collection<UUID> accountIds) {
-    requireTransaction();
     // FOR UPDATE OF b: lock only the balance rows. The accounts table is append-only.
     return jdbc
         .sql(
```

This is the obvious way to break atomicity, and the database refuses it before the crash test can
say anything: the setup deposit fails on its first statement.

```text
Caused by: org.postgresql.util.PSQLException: ERROR: idempotency record cannot be committed without a result
[ERROR] Tests run: 1, Failures: 0, Errors: 1, Skipped: 0
[ERROR] BUILD FAILURE
```

These triggers reject some partial states on their own, because under autocommit each
statement is its own commit:

| Trigger | SQLSTATE | What it rejects here |
|---|---|---|
| `idempotency_keys_have_result` | LG005 | committing a key that has no result yet (the failure above) |
| `journal_entries_balanced`, `postings_balanced` | LG001 | committing an entry with fewer than two or unequal postings |
| `postings_only_with_entry` | LG002 | a posting added by a different transaction than its entry |

Nothing in the database ties a committed entry to its balance updates, its transfer row or its
idempotency key. Variants 1 and 2 are states the triggers allow, which is why this test exists.

## Limits

- This kills the application, not PostgreSQL or the machine. It says nothing about the database's
  durability, `fsync`, or recovery after a database crash or power loss.
- It does not cover a network that stays open but silent. A killed process's socket is closed by the
  operating system, so PostgreSQL sees the disconnect at once when it next reads.
- It covers transfers. Deposits and reversals are not killed here.
- The five points before COMMIT are chosen by statement text. A change in the order of the SQL moves
  them; the check against `pg_stat_activity` then fails rather than passing at the wrong place.
- Run on macOS only so far. It uses nothing macOS-specific, but the Ubuntu CI run is still to come.
