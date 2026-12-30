# Milestone 1 acceptance run

- **Date:** 2026-12-29
- **Commit tested:** `17edc9a`
- **Hardware:** MacBook with Apple M5 Pro, 15 cores, 24 GB memory; Docker had 15 CPUs and 8 GB
- **Software:** macOS 26.6, Docker 29.6.1, Java 25.0.5.1, PostgreSQL 18.7
- **Data:** synthetic, created by the tests

Three new clones from GitHub ran **at the same time** on one machine. Maven packages and the
PostgreSQL image were already downloaded, so this doesn't prove a first-ever download. These runs
check correctness. They are not speed measurements.

## Fresh clone: `make run`

```
Alice deposits 10000             Alice  10000   Bob      0
Alice sends Bob 2500             Alice   7500   Bob   2500
The same request arrives again   Alice   7500   Bob   2500
    first result:  entry 01a2c46b-e87c-7255-8462-185625db3964
    second result: entry 01a2c46b-e87c-7255-8462-185625db3964 (the original, no money moved)
The transfer is reversed         Alice  10000   Bob      0
Reconciliation: 3 accounts and 3 entries checked, 0 differences.
```

## Fresh clone: `make test`

```
Tests run: 31, Failures: 0, Errors: 0, Skipped: 0
Tests run: 201, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

## Critical tests, three rounds

Round 1 is the `make test` run above. Rounds 2 and 3 ran only the six critical test classes:

```bash
cd backend && ./mvnw verify -Dtest=SkipUnitTests -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=SameKeyConcurrencyIT,RandomTransfersIT,OverdraftRaceIT,LostResponseIT,CrashRecoveryIT,RandomOperationsIT
```

| Test | Round 1 | Round 2 | Round 3 |
|---|---|---|---|
| `SameKeyConcurrencyIT` | pass | pass | pass |
| `RandomTransfersIT`: completed / refused for funds | 831 / 169 | 849 / 151 | 852 / 148 |
| `OverdraftRaceIT` (50 races) | pass | pass | pass |
| `LostResponseIT` | pass | pass | pass |
| `CrashRecoveryIT`: kills leaving everything / nothing / part | 13 / 14 / 0 | 14 / 13 / 0 | 13 / 14 / 0 |
| `RandomOperationsIT` (2,200 sequences) | pass | pass | pass |

Every class ends by reconciling its whole ledger, and every reconciliation reported zero differences.
