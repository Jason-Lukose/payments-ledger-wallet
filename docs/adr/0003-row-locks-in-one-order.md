# 3. READ COMMITTED with row locks taken in one order

Date: 2026-12-29. Status: accepted.

## Context
Two transfers can read the same balance at once and both decide there is enough money. Two transfers
in opposite directions can each hold the row the other needs, which is a deadlock.

## Options
- **`SERIALIZABLE` isolation:** PostgreSQL detects unsafe interleavings and aborts one transaction. It
  covers cases we didn't think of, but busy accounts cause many aborts and retries.
- **Optimistic version column:** no waiting, but the same retry problem on busy accounts.
- **`READ COMMITTED` with `SELECT ... FOR UPDATE`:** transactions queue for the rows they need.

## Decision
Use `READ COMMITTED` and lock every balance row an operation needs in a single query, ordered by
account id. Funds are checked only after the locks are held. All locking goes through
`Ledger.lock`. PostgreSQL's order for UUIDs (unsigned bytes) is used, because Java's own UUID order
is different. A service locks first, to check funds; `Ledger.post` then asks for the same locks again.
The transaction already holds them, so this waits for nothing. It is a safety net for a caller that
forgot to lock.

A transaction left idle for 30 seconds is ended by PostgreSQL, so a frozen application can't hold its
locks forever.

Deadlocks and serialization failures are still retried as whole transactions, with a limit and a
random delay. A lost connection is **not** retried automatically: the commit may have happened, so
the caller repeats the request with the same idempotency key.

## Downside accepted
Correctness depends on every new code path locking all its accounts in its first `Ledger.lock` call.
Operations on the same account run one at a time. Every deposit locks the `TEST_FUNDING` row, so
deposits can't run in parallel.
