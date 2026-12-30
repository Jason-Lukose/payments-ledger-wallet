# Plan: Milestone 1, Ledger core

**Status: built on 2026-12-29.** Results are in [docs/results/milestone-1](docs/results/milestone-1).

**Goal:** a Java ledger on real PostgreSQL that can deposit, transfer, and reverse test money, and is
proven correct under duplicate requests, races, and crashes.

**Covers:** L-01 to L-04, the deposit, transfer and reversal parts of L-06, and L-08 to L-10 at the
service level.

**Not in this milestone:** HTTP endpoints, sign-in, holds, refunds, fees (Milestone 2), the iOS app
(3), fraud rules and Kafka (4), load testing (5).

## Decisions already made

| Question | Decision |
|---|---|
| How Java talks to PostgreSQL | Explicit SQL through Spring `JdbcClient` |
| Reversal when the recipient has spent the money | Reject with `REVERSAL_INSUFFICIENT_FUNDS`, move nothing |
| Money while a transfer is under fraud review | Held: available drops, pending rises, until approved or declined |
| GitHub repository | Public |

## Assumptions to confirm

Approving this plan approves these. Say which ones to change.

| # | Assumption | Why |
|---|---|---|
| A1 | No HTTP in Milestone 1. Endpoints arrive in Milestone 2 together with sign-in. | An unauthenticated money endpoint never exists, even briefly. |
| A2 | Each account has one currency and each entry uses one currency. The app shows USD only. No currency exchange. | Keeps rule 1 simple while the schema can still hold other currencies. |
| A3 | Deposits come from a system `TEST_FUNDING` account that may go negative. Only customer accounts are protected by rule 5. | Double entry needs the other side of a deposit to exist. |
| A4 | A business rejection such as `INSUFFICIENT_FUNDS` is stored under its key and replayed. A deadlock or lost connection is not stored. | L-09 says the same key returns the original response. Trying again after adding funds is a new confirmation with a new key. |
| A5 | Keys are scoped to the caller and never expire. | One user can't read another's result, and rule 4 says "never". |
| A6 | Reusing a key with a different request returns `422`. `409` is kept for a duplicate that is still in progress when the wait times out. | L-09 allows either, so this gives each one a meaning. |
| A7 | A reversal corrects a mistake: full amount, once per entry, and can't itself be reversed. A refund (Milestone 2) is a business action and may be partial, up to the original amount. | L-06 lists both but doesn't define the difference. |
| A8 | Holds (Milestone 2) live in their own table, not the journal. Available = posted − active holds. Capture posts the entry; a partial capture releases the rest. | The journal then contains only money that really moved. |
| A9 | Fees (Milestone 2) are a separate `FEE` entry in the same database transaction, zero by default, paid by the sender. | Follows L-01 literally and keeps refunds simple. |
| A10 | A reversal is an operator action, because it corrects a mistake. Nothing exposes it yet; Milestone 2 must restrict it to an operator role. | Found while building: L-06 doesn't say who may reverse. |

## Verified tools (checked 2026-12-29)

| Tool | Use | Notes |
|---|---|---|
| Java | 25 LTS (25.0.5) | Java 27 is newer but not LTS. |
| Spring Boot | 4.2.1 | Runs on Java 17 to 27. Use 4.2, not 4.0: open-source support for 4.0 ends 2026-12-31. |
| PostgreSQL | 18.7 | 19 came out on 2026-11-19. Flyway's page lists 18 as its newest verified version. |
| Flyway, JUnit, JDBC driver | 12.11.0, 6.1.3, 42.7.15 | Versions managed by Spring Boot, so we don't pin our own. |
| Testcontainers | 2.0.5 | Version 2 renamed its modules, so older tutorials won't compile. |
| Maven | Wrapper pinned to 3.10.3 | The repo then doesn't depend on the installed 3.9.11. |
| Spotless, Error Prone, gitleaks | 3.12.0, 2.54.0, 8.30.1 | Formatting, static analysis, secret scanning. |
| Keycloak, Kafka, springdoc | 26.8.4, 4.4.0, 3.3.1 | Not needed until later milestones. |

Everything here is free for this project. Random-sequence tests use a small seeded generator we write
ourselves instead of jqwik: jqwik is in maintenance mode, targets the older JUnit Platform 1.14, and
its maintainers ask that AI coding agents not use it.

## Before task 1: machine setup

| Gap found | Fix | Proof |
|---|---|---|
| The default `java` is version 8; Homebrew's Java 25 is the unpatched first release | `brew upgrade openjdk@25`; the Makefile sets `JAVA_HOME` itself | `make doctor` prints 25.0.5 |
| Docker Desktop is installed but not running | Start Docker Desktop | `docker info` shows a server version |

## Tasks

Run one test class with `make test T=ClassName`. A task is done when its proof passes and is committed.

### Foundation

| # | Task | Proof |
|---|---|---|
| 1 | Repo skeleton: `git init`, `.gitignore`, `.env.example`, Makefile, `compose.yaml` with PostgreSQL 18.7, Maven wrapper, empty Spring Boot app | `make doctor && make build` passes; `git check-ignore PROJECT_REQUIREMENTS.md` prints the file name |
| 2 | Quality gates: Spotless, Error Prone, gitleaks | `make lint` passes, then fails on a planted format error, a planted bug pattern, and a planted fake secret |
| 3 | Public GitHub repo and CI running lint, tests, and secret scan on every pull request | `gh pr checks` is green on a real pull request |

### Database

| # | Task | Proof |
|---|---|---|
| 4 | Migration 1: `accounts`, `account_balances`, `journal_entries`, `postings`, `transfers`, `idempotency_keys`; separate owner and runtime database roles | `SchemaIT`: migrates an empty database; the runtime role can't alter tables |
| 5 | Migration 2: rules enforced by PostgreSQL | `LedgerConstraintsIT`, using raw SQL that bypasses Java. Each of these is rejected: unbalanced entry, entry with no postings, zero or negative amount, currency mismatch, negative customer balance, update, delete or truncate of posted rows, and adding postings to an already committed entry |

### Ledger

| # | Task | Proof |
|---|---|---|
| 6 | `Money`, `Posting`, `JournalEntry` in plain Java | `MoneyTest`, `JournalEntryTest`: overflow throws, currencies can't mix, unbalanced entries can't be built |
| 7 | Post an entry atomically: lock balances in id order, write entry and postings, update balances | `PostEntryIT`: a failure injected at each step leaves zero rows and unchanged balances |
| 8 | Deposit and transfer | `TransferServiceIT`: success, exact balance, one cent short, same account, unknown account, wrong currency |
| 9 | Idempotency: caller-scoped key, request hash, stored result | `IdempotencyIT`: replay is identical, different request is refused, rejections replay, two callers can use the same key, a rolled-back attempt leaves the key usable |
| 10 | Bounded retry with jitter for deadlocks and serialization failures | `ConflictRetryIT`: a real forced deadlock recovers with one transfer; retries stop at the limit |
| 11 | Reversal | `ReversalIT`: restores both balances, second reversal refused, recipient short of funds refused with nothing moved |
| 12 | Reconciliation job: recompute balances from postings in one snapshot, report differences, never auto-correct | `ReconciliationIT`: clean ledger reports zero; a deliberately corrupted balance is reported with the exact difference |

### The six critical tests

Each one runs on real PostgreSQL and finishes with reconciliation reporting zero differences. Each is
also shown **failing once** with its protection removed, so we know it can catch the bug.

| # | Test | Expected | Proof |
|---|---|---|---|
| 13 | 100 simultaneous requests, one key | One transfer, 100 identical results | `SameKeyConcurrencyIT` |
| 14 | 1,000 random concurrent transfers, 20 accounts | Total unchanged, no negative balance | `RandomTransfersIT` |
| 15 | Two transfers that together exceed the balance | Exactly one succeeds | `OverdraftRaceIT` |
| 16 | Response lost after commit, then retry | Original result, money moved once | `LostResponseIT` |
| 17 | Separate Java process killed with `SIGKILL` before, during, and just after commit | Fully recorded or not at all; a retry ends with exactly one transfer | `CrashRecoveryIT` |
| 18 | Thousands of random operation sequences compared with a simple in-memory model | Same balances and all rules hold; the seed is printed | `RandomOperationsIT` |

### Finish

| # | Task | Proof |
|---|---|---|
| 19 | `make run`: starts PostgreSQL, migrates, runs a scripted deposit, transfer, duplicate, and reversal, then reconciles | The output shows the duplicate returning the first result and zero differences |
| 20 | ADRs, `docs/ACCEPTANCE.md` mapping each requirement to its test, README quick start, updated `CLAUDE.md` | Every test named in `ACCEPTANCE.md` exists and passes |
| 21 | Fresh-clone check, plus the concurrency tests three times, saved to `docs/results/` with commit, hardware, and raw output | `git clone` into an empty folder, then `make run` and `make test` pass |

## Order and parallel work

Agents run in parallel only when they don't touch the same files.

| Wave | Tasks | How |
|---|---|---|
| 1 | 1 | One agent: everything depends on it |
| 2 | 2 and 3 / 4 and 5 / 6 | Three agents: tooling, database, domain classes |
| 3 | 7, 8, 9, 10 in order | One agent: same service and repository code |
| 4 | 11 / 12 | Two agents |
| 5 | 13 to 16 / 17 / 18 | Three agents, one test class per file |
| 6 | 19, 20, 21 | One agent, then an independent review of the whole diff |

## Key design choices and what they cost

| Choice | Alternative | Downside accepted |
|---|---|---|
| `READ COMMITTED` with row locks in id order | `SERIALIZABLE` with retries | Every new code path must follow the lock order |
| Idempotency key saved in the same transaction as the money movement | Separate "in progress" record | A duplicate waits on the first request and holds a connection meanwhile |
| Stored balance updated by Java, checked by reconciliation | Balance computed from postings each time | The stored copy could drift, so the job must run and be watched |
| Balanced-entry rule checked by a deferred trigger at commit | Java check only | Trigger cost on every entry, measured in Milestone 5 |

**Known risk:** every deposit locks the one `TEST_FUNDING` balance row, so deposits can't run in
parallel. Transfers between customers are unaffected. Fees in Milestone 2 would hit the same limit.

## Milestone 1 acceptance check

1. `make lint` and `make test` pass locally, and CI is green on the pull request.
2. Tasks 13 to 18 pass, with the saved evidence that each can fail.
3. Reconciliation reports zero differences after every one of them.
4. A fresh clone runs with `make run`.

Then stop, show the real output, and review the design decisions before Milestone 2.

## Notes for later milestones

- **2:** Keycloak's refresh-token rotation is off by default; turn on "Revoke Refresh Token". Use
  26.5.6 or newer, which fixes a token-reuse race (CVE-2026-1035).
- **3:** a free Apple account can't use associated domains or push notifications. Sign-in must return
  to the app through a custom URL scheme, and M-18's push half needs the $99 program. Free builds
  stop opening after 7 days, so reinstall shortly before recording a demo.
- **3:** decide how a physical iPhone reaches the backend and Keycloak on the Mac. Default: home
  network.
- **3:** CI needs GitHub's `xcode-27` runner. `macos-latest` is still macOS 26.
