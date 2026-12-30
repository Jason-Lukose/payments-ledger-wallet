# Payments Ledger and iOS Wallet

You tap Send, the connection drops, and you tap again. Did you pay once, twice, or not at all?

This project answers "once", every time. It is a test-money payments system in two parts: a Java
backend that records every movement of money with double-entry accounting, and a SwiftUI iPhone
wallet. **Test money only:** no real cards, bank accounts, or payment processors.

**Status:** the ledger core works and is tested. It has no HTTP API or iOS app yet; those are
Milestones 2 and 3.

## See it work

You need Java 25 and Docker, running.

```bash
make run
```

This starts PostgreSQL, creates the schema, and plays a short story: a payment, the same payment
arriving a second time, and a reversal. Amounts are in cents.

```
Alice deposits 10000             Alice  10000   Bob      0
Alice sends Bob 2500             Alice   7500   Bob   2500
The same request arrives again   Alice   7500   Bob   2500
    first result:  entry 01a2c45b-be47-774c-9c28-d81d21cd98d9
    second result: entry 01a2c45b-be47-774c-9c28-d81d21cd98d9 (the original, no money moved)
The transfer is reversed         Alice  10000   Bob      0
Reconciliation: 3 accounts and 3 entries checked, 0 differences.
```

| Command | What it does |
|---|---|
| `make test` | Every test. Integration tests use real PostgreSQL in Docker |
| `make test T=CrashRecoveryIT` | One test class |
| `make lint` | Formatting, static analysis, and a secret scan |
| `make down` | Stops PostgreSQL and deletes its data |

## How a payment works

Every step is in one database transaction, so a crash leaves all of it or none of it.

```mermaid
flowchart TD
    A[Request with an idempotency key] --> B[Insert the key]
    B -->|key already used| C[Return the stored result]
    B -->|new key| D[Lock both balances, always in the same order]
    D --> E{Allowed and enough money?}
    E -->|no| F[Store the rejection]
    E -->|yes| G[Write the journal entry and postings, update balances]
    G --> H[Store the result]
    F --> I[Commit]
    H --> I
```

The ledger rules live in Java, for clear errors, and again in PostgreSQL, in case the Java code has
a bug. PostgreSQL itself refuses unbalanced entries, changes to posted history, and negative customer
balances. A reconciliation job recalculates every balance from the postings and reports differences.

The reasons behind the design, and what each choice costs, are in [docs/adr](docs/adr).

## Evidence

Six tests cover the ways payment systems usually lose money: duplicate requests, races, overdrafts,
lost responses, crashes, and unusual sequences. Each was also run with its protection removed, to
show that it can fail. The raw output is in [docs/results/milestone-1](docs/results/milestone-1), and
[docs/ACCEPTANCE.md](docs/ACCEPTANCE.md) maps each requirement to its test.

Speed has not been measured yet.

## Known limitations

- No HTTP API, sign-in, or permission checks on reversals yet. Nothing exposes the ledger.
- Every deposit locks the one funding account, so deposits run one at a time.
- Idempotency keys are kept forever, so that table only grows.
- The crash test kills the application, not PostgreSQL.

## Cost

Everything runs locally and is free. Docker Desktop is free for personal use, education, and small
businesses.
