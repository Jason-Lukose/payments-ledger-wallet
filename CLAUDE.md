# Payments Ledger and iOS Wallet

## Purpose
A test-money payments system for people sending money over unreliable mobile connections: a Java
double-entry ledger and a SwiftUI wallet. It makes sure a payment happens exactly once, balances are
always right, and suspicious transfers are stopped before money moves.

## Current status
Milestone: 2 (Secure API), complete on 2026-12-30. Evidence: `docs/results/milestone-2/acceptance.md`.
Done: the ledger core (Milestone 1), holds, refunds, fees, sign-in through Keycloak, ownership checks,
the HTTP API, rate limits, private logs, an independent security review and its fixes.
Next: Milestone 3 (iOS app), in progress: `docs/plans/milestone-3.md`. Before a physical iPhone connects (Milestone 5),
replace the demo passwords, and settle HTTPS and a connection limit per address.
Known issues: see "Known limitations" in `README.md`.

## Commands

| Purpose | Command |
|---|---|
| Setup | `make setup` |
| Start PostgreSQL, Keycloak and the API | `make run` (Ctrl-C stops the API) |
| Run the demo | `make demo`, while `make run` is running |
| Test | `make test`, or one class with `make test T=ClassName` |
| Update the committed API document | `make test T=OpenApiIT UPDATE_OPENAPI=true` |
| Lint | `make lint` (format check, Error Prone, secret scan) |
| Fix formatting | `make format` |
| Test, lint, format the iOS app | `make ios-test`, `make ios-lint`, `make ios-format` (Xcode 27.3) |
| Test real sign-in in the app | `make ios-e2e`, needs Docker; starts and removes a backend of its own |
| Fast tests of the app's logic | `cd ios/WalletKit && swift test`, seconds, without a simulator |
| Benchmark | None yet (Milestone 5) |
| Tear down | `make down` (deletes local database data; stop the API first) |

## Architecture
| Part | Location | Role |
|---|---|---|
| Ledger backend | `backend/` | Java 25, Spring Boot 4.2, explicit SQL through `JdbcClient` |
| Money operations | `.../ledger/service/` | `Ledger` is the only code that locks balances and posts entries; `IdempotentExecutor` wraps every money operation |
| HTTP API | `.../ledger/api/`, `.../ledger/web/` | Endpoints; error format, required key, strict JSON, body limit |
| Sign-in and limits | `.../ledger/security/`, `.../ledger/profile/`, `.../ledger/ratelimit/` | Token checks; wallet at first sign-in; requests per user |
| Entries and amounts | `.../ledger/domain/` | Plain Java, no Spring or SQL |
| Reconciliation | `.../ledger/reconciliation/` | Recalculates balances from postings; reports, never corrects |
| Critical tests | `backend/src/test/.../critical/` | The six tests in `docs/ACCEPTANCE.md`, and the independent model of the ledger |
| Demo | `backend/src/test/.../demo/` | `make demo`, over real HTTP |
| Realm | `backend/keycloak/ledger-realm.json` | Keycloak client, sign-in rules, demo users |
| Database schema | `backend/src/main/resources/db/migration/` | Flyway migrations; constraints and triggers that enforce the ledger rules |
| Local services | `compose.yaml` | PostgreSQL 18 and Keycloak; Kafka in Milestone 4 |
| iOS app | `ios/LedgerWallet/` | SwiftUI screens only |
| iOS logic | `ios/WalletKit/` | Money, API client, sign-in, payments, storage. No views. `ContractTests` compares it with `backend/openapi.json` |
| Decisions, evidence | `docs/adr/`, `docs/results/`, `docs/ACCEPTANCE.md` | Why, proof, and requirement-to-test map |

How money moves, all in one database transaction:
1. Insert the idempotency key. A simultaneous duplicate waits here, then replays the stored result.
2. Lock the balance rows in account-id order.
3. Check funds: available = posted − held. A rejection is stored under the key and moves nothing.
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
- **Money in Swift:** the `Money` type, with `Int64` minor units. `make ios-lint` refuses `Double`.
- **Errors:** expected outcomes such as `INSUFFICIENT_FUNDS` are typed results with stable codes.
  Exceptions are for bugs and infrastructure failures.
- **Ownership:** the caller's id comes only from the token, and every service method takes it. Someone
  else's things answer `404`. A new endpoint needs a case in `OwnershipIT`, or the build fails.
- **Logs:** row ids, result codes and counts only. The full rule is in `application.yaml`.
- **Database roles:** the API runs as `ledger_app`, migrations as `ledger_owner`. Neither is a superuser.
- **Migrations:** never edit one that has been merged. Add a new one.
- **Tests:** `*Test` is a fast unit test. `*IT` runs on real PostgreSQL through Testcontainers, never
  an in-memory database. Random tests print their seed so a failure can be replayed.
- **Data:** synthetic only. No secrets, tokens, or personal data in Git, logs, or screenshots.
- **Commits:** small, imperative subject, one idea each. Work on a branch and merge by pull request.
- **Public repo:** `PROJECT_REQUIREMENTS.md` is private planning material and stays out of Git.
- **Screen tests:** GitHub runs only the fast iOS tests. Run `make ios-test` and `make ios-e2e` on a Mac before
  each merge, and put the results in the pull request.
- **Milestones:** one at a time. Update this file at the end of each.

## Decisions
- [1. Explicit SQL through JdbcClient](docs/adr/0001-explicit-sql-with-jdbcclient.md)
- [2. Double-entry model with a stored balance](docs/adr/0002-double-entry-model.md)
- [3. Row locks in one order](docs/adr/0003-row-locks-in-one-order.md)
- [4. Idempotency key commits with the money](docs/adr/0004-idempotency-in-the-money-transaction.md)
- [5. Reversals never overdraw](docs/adr/0005-reversals-never-overdraw.md)
- [6. Hold funds during review](docs/adr/0006-hold-funds-during-review.md)
- [7. Keycloak signs in, the token names the caller](docs/adr/0007-keycloak-signs-in-and-the-token-names-the-caller.md)
- [8. Holds are a stored amount](docs/adr/0008-holds-are-a-stored-amount-beside-the-balance.md)
- [9. Refunds and reversals differ](docs/adr/0009-refunds-and-reversals-are-different-operations.md)
- [10. Fail quickly, retry safely](docs/adr/0010-fail-quickly-and-let-the-client-retry.md)

## Measured results
Nothing measured yet.

| Metric | Value | Date | Raw output |
|---|---|---|---|
