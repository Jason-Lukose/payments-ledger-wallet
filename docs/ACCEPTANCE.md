# Acceptance map

Each requirement in scope for a finished milestone, and the test or check that proves it. Run a test
with `make test T=ClassName`.

## Ledger rules

| Rule | Java | PostgreSQL |
|---|---|---|
| 1. Debits equal credits | `JournalEntryTest` | `LedgerConstraintsIT` |
| 2. Posted entries never change | `ReversalIT` | `LedgerConstraintsIT`, `SchemaIT` |
| 3. Integer amounts with a currency | `MoneyTest` | `LedgerConstraintsIT` |
| 4. One key moves money once | `IdempotencyIT`, `SameKeyConcurrencyIT` | `LedgerConstraintsIT` |
| 5. Customer balances stay at zero or above | `TransferServiceIT`, `OverdraftRaceIT` | `LedgerConstraintsIT` |
| 6. Test money only | Manual: no payment provider in `backend/pom.xml`; deposits come from `TEST_FUNDING` | |

## Milestone 1 requirements

| ID | Requirement | Proof | Status |
|---|---|---|---|
| L-01 | Accounts, journal entries and postings | `SchemaIT`, `PostEntryIT` | Deposits, transfers and reversals. Refunds and fees: Milestone 2 |
| L-02 | Entry and postings in one transaction | `PostEntryIT`, `CrashRecoveryIT` | Done |
| L-03 | Rules enforced in Java and the database | Table above | Done |
| L-04 | Stored balance, and a job that recalculates it | `ReconciliationIT` | Done |
| L-06 | Money operations | `TransferServiceIT`, `ReversalIT` | Deposit, transfer and reversal. The rest: Milestone 2 |
| L-08 | Idempotency key, request hash and stored response | `IdempotencyIT`, `RequestHashTest` | Done in the service. The HTTP header: Milestone 2 |
| L-09 | Same request replays, changed request is refused, simultaneous requests move money once | `IdempotencyIT`, `SameKeyConcurrencyIT` | Done in the service. HTTP status codes: Milestone 2 |
| L-10 | Consistent lock order and safe retries | `ConflictRetryIT`, `ConflictRetryTest`, `RandomTransfersIT` | Done |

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
| Runs from a clean clone with one command | Manual: `git clone`, then `make run`. [Output](results/milestone-1/acceptance.md) |
| CI checks formatting, static analysis and tests on every pull request | [Workflow](../.github/workflows/ci.yml) |
| No secrets in Git | `make secrets`, also in CI, scans the full history |
| Synthetic data only | Manual: tests and the demo create random ids and invented amounts |
| Design choices recorded | [docs/adr](adr) |
