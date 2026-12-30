# OverdraftRaceIT

Critical test 15: two transfers of 60 and 70 from a balance of 100, with different keys, over 50 rounds on fresh accounts. Each round holds the sender's balance row until both requests are blocked, so every round is a real race.

- Date: 2026-12-29
- Commit tested: `112f6dee10a7629d0b90a9041bcc1ea26bb15fde`
- Command: `make test T=OverdraftRaceIT`

## Passing

```text
[INFO] Running com.ledgerwallet.ledger.critical.OverdraftRaceIT
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 5.641 s -- in com.ledgerwallet.ledger.critical.OverdraftRaceIT
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  7.071 s
[INFO] Finished at: 2026-12-29T18:42:59-06:00
```

## Failing with the protection removed

Each change was made on its own in a working copy, the class was run, and the change was discarded with `git checkout`. Output is trimmed: stack frames and long lines are cut.

### No `FOR UPDATE`

Both requests read 100 and both proceed. The database CHECK `account_balances_not_negative` catches the second one: no money is lost, but the caller gets an exception where it should get `INSUFFICIENT_FUNDS`. Fails in round 1.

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
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.824 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.OverdraftRaceIT
[ERROR] com.ledgerwallet.ledger.critical.OverdraftRaceIT.exactlyOneOfTwoTransfersThatTogetherOverdrawSucceeds -- Time elapsed: 0.418 s <<< FAILURE!
java.lang.AssertionError: 
1 of 2 tasks failed; first cause: org.postgresql.util.PSQLException: ERROR: new row for relation "account_balances" violates check constraint "account_balances_not_negative"
  Detail: Failing row contains (01a2c465-c923-7e0a-86fc-15f600ea3205, USD, f, -30, 2026-12-29 18:42:14.750218-06).
Caused by: org.postgresql.util.PSQLException: ERROR: new row for relation "account_balances" violates check constraint "account_balances_not_negative"
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```

### No `FOR UPDATE` and no CHECK constraint

With both layers gone, both transfers complete and the account is overdrawn.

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
diff --git a/backend/src/main/resources/db/migration/V1__ledger_tables.sql b/backend/src/main/resources/db/migration/V1__ledger_tables.sql
--- a/backend/src/main/resources/db/migration/V1__ledger_tables.sql
+++ b/backend/src/main/resources/db/migration/V1__ledger_tables.sql
@@ -32,8 +32,7 @@ CREATE TABLE account_balances (
   balance_minor bigint NOT NULL DEFAULT 0,
   updated_at timestamptz NOT NULL DEFAULT now(),
   FOREIGN KEY (account_id, currency, allow_negative)
-    REFERENCES accounts (id, currency, allow_negative),
-  CONSTRAINT account_balances_not_negative CHECK (allow_negative OR balance_minor >= 0)
+    REFERENCES accounts (id, currency, allow_negative)
 );
 
 CREATE TABLE journal_entries (
```

```text
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 3.709 s <<< FAILURE! -- in com.ledgerwallet.ledger.critical.OverdraftRaceIT
[ERROR] com.ledgerwallet.ledger.critical.OverdraftRaceIT.exactlyOneOfTwoTransfersThatTogetherOverdrawSucceeds -- Time elapsed: 0.430 s <<< FAILURE!
java.lang.AssertionError: 
[round 1: [Completed[entryId=01a2c465-ea54-75ef-b27b-576c8c4956d8, transferId=01a2c465-ea60-7811-8193-100cef8c9284, fromAccountId=01a2c465-ea21-7c57-92ad-d41a4eada454, toAccountId=01a2c465-ea27-7f02-bbf1-730c73730fbd, amount=Money ...
Expected size: 1 but was: 2 in:
[Completed[entryId=01a2c465-ea54-75ef-b27b-576c8c4956d8, transferId=01a2c465-ea60-7811-8193-100cef8c9284, fromAccountId=01a2c465-ea21-7c57-92ad-d41a4eada454, toAccountId=01a2c465-ea27-7f02-bbf1-730c73730fbd, amount=Money[minorUnit ...
    Completed[entryId=01a2c465-ea5b-7550-a9c4-b8e20162b2a4, transferId=01a2c465-ea62-7eb3-9e60-c93f8b456372, fromAccountId=01a2c465-ea21-7c57-92ad-d41a4eada454, toAccountId=01a2c465-ea29-7521-855c-9fe6f13c9760, amount=Money[minorU ...
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[ERROR] BUILD FAILURE
```
