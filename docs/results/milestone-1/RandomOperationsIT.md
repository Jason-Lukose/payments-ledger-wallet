# RandomOperationsIT: proof that it can fail

PLAN.md task 18. The ledger is compared with `LedgerModel` after every operation of thousands of
random sequences.

- Date: 2026-12-29
- Code under test: commit `30bcab3`
- Command: `make test T=RandomOperationsIT`
- Rerun one sequence: `LEDGER_SEQUENCE_SEED=<seed> make test T=RandomOperationsIT`

Each run uses 200 sequences from the fixed seed 20261229 and 2,000 from a new random seed, which
it prints. A single-sequence rerun skips the coverage minimums.

## Planted bugs

Each was planted alone, in a working copy only, and removed with `git checkout`. None was
committed. The output below is the first failing sequence, cut before the stack trace.

| # | Planted bug | Seed that caught it |
|---|---|---|
| 1 | A reversal skips the funds check | `-8906833782195976031` |
| 2 | A replay ignores the request hash | `5216938145288892992` |
| 3 | Off by one: a transfer of the exact balance is refused | `5216938145288892992` |
| 4 | A reversal can be reversed | `7540695123853364374` |
| 5 | The stored result loses the transfer id | `7540695123853364374` |
| 6 | The transfer request hash leaves out the currency | `7540695123853364374` |
| 7 | Off by one: a reversal that would leave exactly zero is refused | `7540695123853364374` |

### 1. A reversal skips the funds check

Caught. PostgreSQL also refused the write, so the test failed on that exception.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
@@ -73,9 +73,6 @@ public class ReversalService {
               return account.ownerId() != null
                   && account.balance().plus(change.getValue()).isNegative();
             });
-    if (someoneIsShort) {
-      return new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS);
-    }
 
     UUID reversalId = ledger.post(reversal);
     return new Completed(
```

```text
Sequence seed -8906833782195976031 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=-8906833782195976031 make test T=RandomOperationsIT
 1 deposit         alice key-0 deposit 114 USD into alice-2 => completed entry#0: 114 USD from TEST_FUNDING to alice-2
 2 transfer        alice key-1 transfer 51 USD from alice-2 to alice-1 => completed entry#1: 51 USD from alice-2 to alice-1
 3 replay          alice key-1 transfer 51 USD from alice-2 to alice-1 => completed entry#1: 51 USD from alice-2 to alice-1
 4 reversal        bob key-2 reverse entry#0
org.springframework.dao.DataIntegrityViolationException: PreparedStatementCallback; SQL [UPDATE account_balances
   SET balance_minor = balance_minor + ?, updated_at = now()
 WHERE account_id = ?
]; ERROR: new row for relation "account_balances" violates check constraint "account_balances_not_negative"
  Detail: Failing row contains (01a2c458-8539-73d0-8f7b-9e0f43ffcf41, USD, f, -51, 2026-12-29 18:27:45.352658-06).
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.311 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 2. A replay ignores the request hash

Caught.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -196,8 +196,7 @@ class IdempotentExecutor {
         .param("caller", callerId)
         .param("key", key)
         .<MoneyResult>query((row, n) -> {
-          if (!row.getString("operation").equals(operation)
-              || !Arrays.equals(row.getBytes("request_hash"), requestHash)) {
+          if (!row.getString("operation").equals(operation)) {
             return new Rejected(Code.IDEMPOTENCY_KEY_REUSED);
           }
           String code = row.getString("code");
```

```text
Sequence seed 5216938145288892992 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=5216938145288892992 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 285 USD into alice-2 => ACCOUNT_NOT_FOUND
 2 changed request bob key-0 deposit 285 EUR into alice-2 => ACCOUNT_NOT_FOUND
org.opentest4j.AssertionFailedError: [result of step 2]
expected: Rejected[code=IDEMPOTENCY_KEY_REUSED]
 but was: Rejected[code=ACCOUNT_NOT_FOUND]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.291 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 3. Off by one: a transfer of the exact balance is refused

Caught.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java b/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
@@ -115,7 +115,7 @@ public class TransferService {
         || !to.balance().currency().equals(amount.currency())) {
       return new Rejected(Code.CURRENCY_MISMATCH);
     }
-    if (from.balance().minorUnits() < amount.minorUnits()) {
+    if (from.balance().minorUnits() <= amount.minorUnits()) {
       return new Rejected(Code.INSUFFICIENT_FUNDS);
     }
 
```

```text
Sequence seed 5216938145288892992 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=5216938145288892992 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 285 USD into alice-2 => ACCOUNT_NOT_FOUND
 2 changed request bob key-0 deposit 285 EUR into alice-2 => IDEMPOTENCY_KEY_REUSED
 3 deposit         bob key-1 deposit -38 USD into bob-1 => INVALID_AMOUNT
 4 transfer        alice key-2 transfer 1 USD from alice-1 to bob-1 => INSUFFICIENT_FUNDS
 5 changed request bob key-1 deposit -38 EUR into bob-1 => IDEMPOTENCY_KEY_REUSED
 6 transfer        alice key-3 transfer 1 EUR from alice-eur to bob-1 => CURRENCY_MISMATCH
 7 deposit         alice key-4 deposit 0 USD into alice-eur => INVALID_AMOUNT
 8 deposit         alice key-5 deposit 90 USD into alice-1 => completed entry#0: 90 USD from TEST_FUNDING to alice-1
 9 deposit         alice key-6 deposit 225 EUR into alice-eur => UNSUPPORTED_CURRENCY
10 replay          alice key-5 deposit 90 USD into alice-1 => completed entry#0: 90 USD from TEST_FUNDING to alice-1
11 changed request alice key-2 transfer 1 USD from bob-1 to bob-1 => IDEMPOTENCY_KEY_REUSED
12 deposit         bob key-7 deposit 185 EUR into unknown-account => ACCOUNT_NOT_FOUND
13 deposit         alice key-8 deposit 285 EUR into alice-eur => UNSUPPORTED_CURRENCY
14 reversal        operator key-9 reverse entry#0 => completed entry#1: 90 USD from alice-1 to TEST_FUNDING
15 deposit         bob key-10 deposit 69 USD into bob-1 => completed entry#2: 69 USD from TEST_FUNDING to bob-1
16 deposit         alice key-11 deposit 0 USD into alice-1 => INVALID_AMOUNT
17 transfer        bob key-12 transfer 44 USD from bob-1 to alice-1 => completed entry#3: 44 USD from bob-1 to alice-1
18 deposit         alice key-13 deposit 214 EUR into alice-eur => UNSUPPORTED_CURRENCY
19 transfer        bob key-14 transfer 2 USD from bob-1 to alice-1 => completed entry#4: 2 USD from bob-1 to alice-1
20 transfer        alice key-12 transfer 46 USD from alice-1 to alice-2 => INSUFFICIENT_FUNDS
org.opentest4j.AssertionFailedError: [result of step 20]
expected: Completed[entryId=null, transferId=null, fromAccountId=01a2c458-bac5-787a-acbc-c1de68ea0b48, toAccountId=01a2c458-bac8-7ee1-ae37-0da49c533484, amount=Money[minorUnits=46, currency=USD]]
 but was: Rejected[code=INSUFFICIENT_FUNDS]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.130 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 4. A reversal can be reversed

Caught. Deleting the check alone is not enough, because `JournalEntry` refuses a reversal with no original id, so the plant also disguises the type.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
@@ -54,16 +54,13 @@ public class ReversalService {
         ledger.lock(postings.stream().map(Posting::accountId).toList());
 
     EntryType type = typeOf(entryId);
-    if (type == EntryType.REVERSAL) {
-      return new Rejected(Code.ENTRY_NOT_REVERSIBLE);
-    }
     // Must come after the lock. A simultaneous reversal of this entry needs the same locks, so it
     // has committed by now, and under READ COMMITTED this new statement sees it.
     if (isReversed(entryId)) {
       return new Rejected(Code.ALREADY_REVERSED);
     }
     Money amount = postings.getFirst().amount();
-    JournalEntry original = new JournalEntry(type, amount.currency(), postings, null);
+    JournalEntry original = new JournalEntry(EntryType.TRANSFER, amount.currency(), postings, null);
     JournalEntry reversal = JournalEntry.reversalOf(entryId, original);
     // Only customer accounts (those with an owner) must stay at zero or above.
     boolean someoneIsShort =
```

```text
Sequence seed 7540695123853364374 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=7540695123853364374 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 186 USD into bob-1 => completed entry#0: 186 USD from TEST_FUNDING to bob-1
 2 transfer        alice key-1 transfer -32 USD from alice-1 to bob-1 => INVALID_AMOUNT
 3 reversal        bob key-2 reverse entry#0 => completed entry#1: 186 USD from bob-1 to TEST_FUNDING
 4 deposit         alice key-3 deposit 259 EUR into alice-1 => CURRENCY_MISMATCH
 5 transfer        alice key-4 transfer 0 EUR from alice-eur to alice-1 => INVALID_AMOUNT
 6 changed request alice key-1 transfer -32 EUR from alice-1 to bob-1 => IDEMPOTENCY_KEY_REUSED
 7 transfer        alice key-5 transfer 1 USD from alice-1 to bob-1 => INSUFFICIENT_FUNDS
 8 deposit         alice key-6 deposit 34 EUR into alice-eur => UNSUPPORTED_CURRENCY
 9 transfer        bob key-7 transfer 1 USD from bob-1 to alice-2 => INSUFFICIENT_FUNDS
10 deposit         bob key-8 deposit -37 USD into bob-1 => INVALID_AMOUNT
11 transfer        bob key-9 transfer 0 USD from bob-1 to alice-1 => INVALID_AMOUNT
12 transfer        bob key-3 transfer 1 EUR from alice-eur to bob-1 => ACCOUNT_NOT_FOUND
13 reversal        bob key-10 reverse entry#1 => completed unknown-entry: 186 USD from TEST_FUNDING to bob-1
org.opentest4j.AssertionFailedError: [result of step 13]
expected: Rejected[code=ENTRY_NOT_REVERSIBLE]
 but was: Completed[entryId=01a2c458-d3fe-7a97-ae05-a5278500538a, transferId=null, fromAccountId=01a2c458-d24c-70e3-8133-33a92fb3111e, toAccountId=01a2c458-d3ad-725a-8cf7-ae1e22be8d96, amount=Money[minorUnits=186, currency=USD]]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 2.837 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 5. The stored result loses the transfer id

Caught.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/IdempotentExecutor.java
@@ -160,7 +160,7 @@ class IdempotentExecutor {
               update
                   .param("code", null)
                   .param("entry", done.entryId())
-                  .param("transfer", done.transferId())
+                  .param("transfer", null)
                   .param("from", done.fromAccountId())
                   .param("to", done.toAccountId())
                   .param("amount", done.amount().minorUnits())
```

```text
Sequence seed 7540695123853364374 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=7540695123853364374 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 186 USD into bob-1 => completed entry#0: 186 USD from TEST_FUNDING to bob-1
 2 transfer        alice key-1 transfer -32 USD from alice-1 to bob-1 => INVALID_AMOUNT
 3 reversal        bob key-2 reverse entry#0 => completed entry#1: 186 USD from bob-1 to TEST_FUNDING
 4 deposit         alice key-3 deposit 259 EUR into alice-1 => CURRENCY_MISMATCH
 5 transfer        alice key-4 transfer 0 EUR from alice-eur to alice-1 => INVALID_AMOUNT
 6 changed request alice key-1 transfer -32 EUR from alice-1 to bob-1 => IDEMPOTENCY_KEY_REUSED
 7 transfer        alice key-5 transfer 1 USD from alice-1 to bob-1 => INSUFFICIENT_FUNDS
 8 deposit         alice key-6 deposit 34 EUR into alice-eur => UNSUPPORTED_CURRENCY
 9 transfer        bob key-7 transfer 1 USD from bob-1 to alice-2 => INSUFFICIENT_FUNDS
10 deposit         bob key-8 deposit -37 USD into bob-1 => INVALID_AMOUNT
11 transfer        bob key-9 transfer 0 USD from bob-1 to alice-1 => INVALID_AMOUNT
12 transfer        bob key-3 transfer 1 EUR from alice-eur to bob-1 => ACCOUNT_NOT_FOUND
13 reversal        bob key-10 reverse entry#1 => ENTRY_NOT_REVERSIBLE
14 changed request alice key-4 transfer 0 USD from alice-eur to alice-1 => IDEMPOTENCY_KEY_REUSED
15 deposit         alice key-11 deposit 22 EUR into alice-eur => UNSUPPORTED_CURRENCY
16 changed request alice key-3 deposit 260 EUR into alice-1 => IDEMPOTENCY_KEY_REUSED
17 deposit         alice key-12 deposit 227 USD into alice-2 => completed entry#2: 227 USD from TEST_FUNDING to alice-2
18 reversal        operator key-13 reverse entry#2 => completed entry#3: 227 USD from alice-2 to TEST_FUNDING
19 deposit         alice key-14 deposit 192 USD into alice-2 => completed entry#4: 192 USD from TEST_FUNDING to alice-2
20 reversal        operator key-15 reverse entry#2 => ALREADY_REVERSED
21 reversal        operator key-16 reverse entry#0 => ALREADY_REVERSED
22 transfer        alice key-17 transfer 1 EUR from alice-eur to alice-2 => CURRENCY_MISMATCH
23 transfer        alice key-18 transfer 0 EUR from alice-2 to alice-1 => INVALID_AMOUNT
24 transfer        alice key-19 transfer 192 USD from alice-2 to bob-1 => completed entry#5: 192 USD from alice-2 to bob-1
25 reversal        operator key-20 reverse entry#3 => ENTRY_NOT_REVERSIBLE
26 deposit         alice key-21 deposit 61 EUR into alice-eur => UNSUPPORTED_CURRENCY
27 replay          alice key-19 transfer 192 USD from alice-2 to bob-1 => completed entry#5: 192 USD from alice-2 to bob-1
org.opentest4j.AssertionFailedError: [result of step 27]
expected: Completed[entryId=01a2c458-eed6-78bd-80cd-14fd4ad9b821, transferId=01a2c458-eed8-76bf-9885-abcefef00721, fromAccountId=01a2c458-ee3b-76c0-9b0e-36e50deb4243, toAccountId=01a2c458-ee3c-7e03-825d-cea7f360a269, amount=Money[minorUnits=192, currency=USD]]
 but was: Completed[entryId=01a2c458-eed6-78bd-80cd-14fd4ad9b821, transferId=null, fromAccountId=01a2c458-ee3b-76c0-9b0e-36e50deb4243, toAccountId=01a2c458-ee3c-7e03-825d-cea7f360a269, amount=Money[minorUnits=192, currency=USD]]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.443 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 6. The transfer request hash leaves out the currency

Caught.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java b/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/TransferService.java
@@ -53,8 +53,7 @@ public class TransferService {
             command.callerId().toString(),
             command.fromAccountId().toString(),
             command.toAccountId().toString(),
-            Long.toString(command.amount().minorUnits()),
-            command.amount().currency()),
+            Long.toString(command.amount().minorUnits())),
         () -> transferLocked(command));
   }
 
```

```text
Sequence seed 7540695123853364374 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=7540695123853364374 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 186 USD into bob-1 => completed entry#0: 186 USD from TEST_FUNDING to bob-1
 2 transfer        alice key-1 transfer -32 USD from alice-1 to bob-1 => INVALID_AMOUNT
 3 reversal        bob key-2 reverse entry#0 => completed entry#1: 186 USD from bob-1 to TEST_FUNDING
 4 deposit         alice key-3 deposit 259 EUR into alice-1 => CURRENCY_MISMATCH
 5 transfer        alice key-4 transfer 0 EUR from alice-eur to alice-1 => INVALID_AMOUNT
 6 changed request alice key-1 transfer -32 EUR from alice-1 to bob-1 => INVALID_AMOUNT
org.opentest4j.AssertionFailedError: [result of step 6]
expected: Rejected[code=IDEMPOTENCY_KEY_REUSED]
 but was: Rejected[code=INVALID_AMOUNT]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.689 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

### 7. Off by one: a reversal that would leave exactly zero is refused

Caught.

```diff
diff --git a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
--- a/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
+++ b/backend/src/main/java/com/ledgerwallet/ledger/service/ReversalService.java
@@ -71,7 +71,7 @@ public class ReversalService {
             .anyMatch(change -> {
               LockedAccount account = accounts.get(change.getKey());
               return account.ownerId() != null
-                  && account.balance().plus(change.getValue()).isNegative();
+                  && !account.balance().plus(change.getValue()).isPositive();
             });
     if (someoneIsShort) {
       return new Rejected(Code.REVERSAL_INSUFFICIENT_FUNDS);
```

```text
Sequence seed 7540695123853364374 failed. Rerun it with:
  LEDGER_SEQUENCE_SEED=7540695123853364374 make test T=RandomOperationsIT
 1 deposit         bob key-0 deposit 186 USD into bob-1 => completed entry#0: 186 USD from TEST_FUNDING to bob-1
 2 transfer        alice key-1 transfer -32 USD from alice-1 to bob-1 => INVALID_AMOUNT
 3 reversal        bob key-2 reverse entry#0 => REVERSAL_INSUFFICIENT_FUNDS
org.opentest4j.AssertionFailedError: [result of step 3]
expected: Completed[entryId=null, transferId=null, fromAccountId=01a2c459-285a-74e1-ac42-0327cba3a46a, toAccountId=01a2c459-26f1-7ed6-adc0-a406616604e2, amount=Money[minorUnits=186, currency=USD]]
 but was: Rejected[code=REVERSAL_INSUFFICIENT_FUNDS]
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 2.791 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[ERROR] BUILD FAILURE
```

## Passing run

From `make test` (all tests) with no planted bug.

```text
Regression seed 20261229, random base seed 8528504651102902515
2200 sequences, 38426 operations, 16650 ms on 6 threads
  completed deposit: 4872
  completed reversal: 2096
  completed transfer: 2375
  operation changed request: 5061
  operation deposit: 10232
  operation replay: 5042
  operation reversal: 7661
  operation transfer: 10430
  refused ACCOUNT_NOT_FOUND: 3204
  refused ALREADY_REVERSED: 975
  refused CURRENCY_MISMATCH: 2413
  refused ENTRY_NOT_FOUND: 3990
  refused ENTRY_NOT_REVERSIBLE: 973
  refused IDEMPOTENCY_KEY_REUSED: 5930
  refused INSUFFICIENT_FUNDS: 2586
  refused INVALID_AMOUNT: 4100
  refused REVERSAL_INSUFFICIENT_FUNDS: 496
  refused SAME_ACCOUNT: 963
  refused UNSUPPORTED_CURRENCY: 1878
  replayed a completion: 1575
  replayed a refusal: 3467
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 16.83 s -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
...
[INFO] Tests run: 160, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## Rerunning one sequence

With bug 4 planted, `LEDGER_SEQUENCE_SEED=7540695123853364374 make test T=RandomOperationsIT`
repeated the same operations and failed at the same step. Without the bug:

```text
Running only the sequence with seed 7540695123853364374
1 sequences, 30 operations, 119 ms on 6 threads
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 3.078 s -- in com.ledgerwallet.ledger.critical.RandomOperationsIT
[INFO] BUILD SUCCESS
```
