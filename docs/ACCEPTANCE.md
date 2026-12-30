# Acceptance map

Each requirement in scope for a finished milestone, and the test or check that proves it. Run a test
with `make test T=ClassName`.

## Ledger rules

| Rule | Java | PostgreSQL |
|---|---|---|
| 1. Debits equal credits | `JournalEntryTest` | `LedgerConstraintsIT` |
| 2. Posted entries never change | `ReversalIT` | `LedgerConstraintsIT`, `SchemaIT` |
| 3. Integer amounts with a currency | `MoneyTest` | `LedgerConstraintsIT` |
| 4. One key moves money once | `IdempotencyIT`, `SameKeyConcurrencyIT`, `MoneyApiIT` | `LedgerConstraintsIT` |
| 5. Customer balances stay at zero or above, held money included | `TransferServiceIT`, `HoldServiceIT`, `OverdraftRaceIT` | `LedgerConstraintsIT`, `HoldConstraintsIT` |
| 6. Test money only | Manual: no payment provider in `backend/pom.xml`; deposits come from `TEST_FUNDING` | |

## Milestone 1 requirements

| ID | Requirement | Proof | Status |
|---|---|---|---|
| L-01 | Accounts, journal entries and postings | `SchemaIT`, `PostEntryIT` | Done |
| L-02 | Entry and postings in one transaction | `PostEntryIT`, `CrashRecoveryIT` | Done |
| L-03 | Rules enforced in Java and the database | Table above | Done |
| L-04 | Stored balance, and a job that recalculates it | `ReconciliationIT` | Done |
| L-06 | Money operations | `TransferServiceIT`, `HoldServiceIT`, `RefundIT`, `ReversalIT` | Done in Milestone 2 |
| L-08 | Idempotency key, request hash and stored response | `IdempotencyIT`, `RequestHashTest`, `MoneyApiIT` | Done in Milestone 2 |
| L-09 | Same request replays, changed request is refused, simultaneous requests move money once | `IdempotencyIT`, `SameKeyConcurrencyIT`, `MoneyApiIT` | Done in Milestone 2 |
| L-10 | Consistent lock order and safe retries | `ConflictRetryIT`, `ConflictRetryTest`, `RandomTransfersIT` | Done |

## Milestone 2 requirements

| ID | Requirement | Proof | Status |
|---|---|---|---|
| L-05 | Available and pending balances shown separately | `HoldServiceIT`, `ActivityIT`, `MoneyApiIT` | Done |
| L-11 | Consistent machine-readable errors | `ErrorFormatIT`, `MoneyApiIT` | Done. `TRANSFER_UNDER_REVIEW`: Milestone 4 |
| L-12 | OpenAPI document, and cursors for activity | `OpenApiIT`, `ActivityIT`, `HoldListIT` | Done |
| L-18 | Authorization code flow with PKCE, short tokens, rotation | `SignInIT`, `TokenIT`, `KeycloakTokenIT` | Done |
| L-19 | Ownership checked on every request | `OwnershipIT`, which takes its endpoints from the application | Done |
| L-20 | Rate limits, and no tokens or personal data in logs | `RateLimitIT`, `LogPrivacyIT`, `RecordPrivacyTest` | Done |

| Also covered | Proof |
|---|---|
| The client drops the connection after sending | `DroppedConnectionIT` |
| Slow clients, a frozen database, Keycloak down, unknown signing keys | `SlowClientIT`, `FrozenDatabaseIT`, `KeycloakDownIT`, `UnknownKeyIT` |
| Fees are charged with the transfer or not at all | `FeeIT` |
| Reconciliation checks holds, refunds and fees, and runs by itself | `ReconciliationIT`, `CleanLedgerIT`, `ReconciliationScheduleIT` |
| Nobody reverses their own entry; at most 10 active holds per payee | `ReversalIT`, `HoldServiceIT`, `RandomOperationsIT` |
| Independent security review | [Findings and fixes](results/milestone-2/security-review.md) |

## The six critical tests

| Expected result | Test | Shown to fail without its protection |
|---|---|---|
| 100 simultaneous requests with one key: one transfer | `SameKeyConcurrencyIT` | [Output](results/milestone-1/SameKeyConcurrencyIT.md) |
| 1,000 random concurrent transfers: total unchanged, none negative | `RandomTransfersIT` | [Output](results/milestone-1/RandomTransfersIT.md) |
| Two transfers that exceed the balance: exactly one succeeds | `OverdraftRaceIT` | [Output](results/milestone-1/OverdraftRaceIT.md) |
| Response lost after commit: retry returns the original | `LostResponseIT` | [Output](results/milestone-1/LostResponseIT.md) |
| Server stops mid-transfer: all or nothing | `CrashRecoveryIT` | [Output](results/milestone-1/CrashRecoveryIT.md) |
| Thousands of random sequences: all rules hold | `RandomOperationsIT` | [Output](results/milestone-1/RandomOperationsIT.md) |

## Project rules

| Rule | Proof |
|---|---|
| Runs from a clean clone with one command | Manual: `git clone`, then `make run`. Output: [Milestone 1](results/milestone-1/acceptance.md), [Milestone 2](results/milestone-2/acceptance.md) |
| CI checks formatting, static analysis and tests on every pull request | [Workflow](../.github/workflows/ci.yml) |
| No secrets in Git | `make secrets`, also in CI, scans the full history |
| Synthetic data only | Manual: tests and the demo create random ids and invented amounts |
| Design choices recorded | [docs/adr](adr) |
