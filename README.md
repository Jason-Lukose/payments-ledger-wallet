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

This starts PostgreSQL, Keycloak (which handles sign-in) and the API, and keeps running. When it
says `Started LedgerApplication`, open a second terminal:

```bash
make demo
```

Three demo users sign in and send real HTTP requests to the API. Every step is checked, and the demo
stops with an error if one is wrong. Amounts are in cents; the columns show the change since the start.

```
                                                        Alice     held      Bob
Alice, Bob and Olivia sign in through Keycloak             +0        0       +0
Alice deposits 10000                                   +10000        0       +0
Alice sends Bob 2500                                    +7500        0    +2500
The same request arrives again, with the same key       +7500        0    +2500
    Both answers name transfer 01a2c813-cb0b-7295-977c-9c95fff944cf.
Alice reserves 3000 for Bob                             +7500     3000    +2500
Bob takes 2000 of it, and the rest is released          +5500        0    +4500
Bob refunds 500 of the transfer                         +6000        0    +4000

Alice reads her activity, newest first:
    REFUND     +500
    CAPTURE   -2000
    TRANSFER  -2500
    DEPOSIT  +10000

Bob asks for Alice's account:       404, the same as for one that doesn't exist
Alice tries to reverse the capture: 403, only an operator may

Neither attempt moved money                             +6000        0    +4000
Olivia, an operator, reverses the capture               +8000        0    +2000
```

If a port is already in use, `make run` says which setting in `.env` to change.

| Command | What it does |
|---|---|
| `make run` | Starts everything. Ctrl-C stops the API; PostgreSQL and Keycloak keep running |
| `make demo` | Plays the story above. Works any number of times |
| `make test` | Every test. Integration tests use real PostgreSQL in Docker |
| `make test T=CrashRecoveryIT` | One test class |
| `make lint` | Formatting, static analysis, and a secret scan |
| `make down` | Removes PostgreSQL and Keycloak, and deletes their data. Stop the API first |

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
