# Payments Ledger and iOS Wallet

## Purpose
A test-money payments system for people sending money over unreliable mobile connections: a Java
double-entry ledger and a SwiftUI wallet. It makes sure a payment happens exactly once, balances are
always right, and suspicious transfers are stopped before money moves.

## Current status
Milestone: 1 (Ledger core), complete on 2026-12-29. Evidence: `docs/results/milestone-1/acceptance.md`.
Done: schema and database rules, deposit, transfer, reversal, idempotency, conflict retries,
reconciliation, the six critical tests, `make run` demo, CI.
Next: Milestone 2 (Secure API), in progress: `docs/plans/milestone-2.md`. It must restrict reversals to an operator role.
Known issues: see "Known limitations" in `README.md`.

## Commands

| Purpose | Command |
|---|---|
| Setup | `make setup` |
| Start PostgreSQL, Keycloak and the API | `make run` (Ctrl-C stops the API) |
| Run the demo | `make demo`, while `make run` is running |
| Test | `make test`, or one class with `make test T=ClassName` |
| Lint | `make lint` (format check, Error Prone, secret scan) |
| Fix formatting | `make format` |
| Benchmark | None yet (Milestone 5) |
| Tear down | `make down` (deletes local database data; stop the API first) |

## Architecture
| Part | Location | Role |
|---|---|---|
| Ledger backend | `backend/` | Java 25, Spring Boot 4.2, explicit SQL through `JdbcClient` |
| Money operations | `.../ledger/service/` | `Ledger` is the only code that locks balances and posts entries; `IdempotentExecutor` wraps every money operation |
| Entries and amounts | `.../ledger/domain/` | Plain Java, no Spring or SQL |
| Reconciliation | `.../ledger/reconciliation/` | Recalculates balances from postings; reports, never corrects |
| Critical tests | `backend/src/test/.../critical/` | The six tests in `docs/ACCEPTANCE.md` |
| Database schema | `backend/src/main/resources/db/migration/` | Flyway migrations; constraints and triggers that enforce the ledger rules |
| Local services | `compose.yaml` | PostgreSQL 18 now; Keycloak in Milestone 2, Kafka in Milestone 4 |
| iOS app | `ios/` (not created yet) | SwiftUI wallet, from Milestone 3 |
| Decisions, evidence | `docs/adr/`, `docs/results/`, `docs/ACCEPTANCE.md` | Why, proof, and requirement-to-test map |

How money moves, all in one database transaction:
1. Insert the idempotency key. A simultaneous duplicate waits here, then replays the stored result.
2. Lock the balance rows in account-id order.
3. Check funds. A rejection is stored under the key and moves nothing.
4. Insert the journal entry and its postings, update the balances, store the result, commit.

## Rules that must never break
1. Every journal entry's debits equal its credits.
2. Posted entries are never edited or deleted. Mistakes are fixed with a reversal.
3. Amounts are integers in the smallest currency unit, always stored with a currency code.
4. The same idempotency key can never move money twice.
5. A customer balance cannot go below zero.
6. **Test money only.** No real cards, bank accounts, or payment processors.

## Conventions
- **Enforce twice:** each ledger rule lives in Java (clear error) and in PostgreSQL (backstop).
- **Money:** `long` minor units plus a currency code. Never `double` or `float`; overflow must throw.
- **Errors:** expected outcomes such as `INSUFFICIENT_FUNDS` are typed results with stable codes.
  Exceptions are for bugs and infrastructure failures.
- **Migrations:** never edit one that has been merged. Add a new one.
- **Tests:** `*Test` is a fast unit test. `*IT` runs on real PostgreSQL through Testcontainers, never
  an in-memory database. Random tests print their seed so a failure can be replayed.
- **Data:** synthetic only. No secrets, tokens, or personal data in Git, logs, or screenshots.
- **Commits:** small, imperative subject, one idea each. Work on a branch and merge by pull request.
- **Public repo:** `PROJECT_REQUIREMENTS.md` is private planning material and stays out of Git.
- **Milestones:** one at a time. Update this file at the end of each.

## Decisions
- [1. Explicit SQL through JdbcClient](docs/adr/0001-explicit-sql-with-jdbcclient.md)
- [2. Double-entry model with a stored balance](docs/adr/0002-double-entry-model.md)
- [3. Row locks in one order](docs/adr/0003-row-locks-in-one-order.md)
- [4. Idempotency key commits with the money](docs/adr/0004-idempotency-in-the-money-transaction.md)
- [5. Reversals never overdraw](docs/adr/0005-reversals-never-overdraw.md)
- [6. Hold funds during review](docs/adr/0006-hold-funds-during-review.md)

## Measured results
Nothing measured yet.

| Metric | Value | Date | Raw output |
|---|---|---|---|
