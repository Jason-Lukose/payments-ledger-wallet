# Payments Ledger and iOS Wallet

## Purpose
A test-money payments system for people sending money over unreliable mobile connections: a Java
double-entry ledger and a SwiftUI wallet. It makes sure a payment happens exactly once, balances are
always right, and suspicious transfers are stopped before money moves.

## Current status
Milestone: 1 (Ledger core), not started. Waiting for approval of `PLAN.md`.
Done: requirements read, tool versions checked (2026-12-29), design questions answered.
Next: `PLAN.md` task 1.
Known issues: none in code (there is no code yet). Machine setup gaps are listed under
"Before task 1" in `PLAN.md`.

## Commands
None of these exist yet. `PLAN.md` task 1 creates the Makefile; delete this line when they work.

| Purpose | Command |
|---|---|
| Setup | `make setup` |
| Run | `make run` |
| Test | `make test` |
| Lint | `make lint` |
| Benchmark | `make bench` (Milestone 5) |
| Tear down | `make down` |

## Architecture
Planned layout. Update it as each part becomes real.

| Part | Location | Role |
|---|---|---|
| Ledger backend | `backend/` | Java 25, Spring Boot 4.2, explicit SQL through `JdbcClient` |
| Database schema | `backend/src/main/resources/db/migration/` | Flyway migrations; constraints and triggers that enforce the ledger rules |
| Local services | `compose.yaml` | PostgreSQL 18 now; Keycloak in Milestone 2, Kafka in Milestone 4 |
| iOS app | `ios/` | SwiftUI wallet, from Milestone 3 |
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
Agreed 2026-12-29. Each becomes an ADR in `docs/adr/` during Milestone 1.
- Persistence is explicit SQL through Spring `JdbcClient`, not JPA/Hibernate.
- A reversal the recipient can no longer cover is rejected and moves nothing.
- A transfer under fraud review holds the sender's funds until it is approved or declined.
- The GitHub repository is public.

## Measured results
Nothing measured yet.

| Metric | Value | Date | Raw output |
|---|---|---|---|
