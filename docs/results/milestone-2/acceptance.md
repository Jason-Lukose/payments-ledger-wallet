# Milestone 2 acceptance run

- **Date:** 2026-12-30
- **Commit tested:** `c951260`
- **Hardware:** MacBook with Apple M5 Pro, 15 cores, 24 GB memory; Docker had 15 CPUs and 8 GB
- **Software:** macOS 26.6, Docker 29.6.1, Java 25, PostgreSQL 18.7, Keycloak 26.8.4
- **Data:** synthetic, created by the tests

Three new clones from GitHub ran **at the same time** on one machine. Maven packages and container
images were already downloaded, so this doesn't prove a first-ever download. These runs check
correctness. They are not speed measurements.

## Fresh clone: `make test`

```
Tests run: 64, Failures: 0, Errors: 0, Skipped: 0
Tests run: 821, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

`make lint` (format, static analysis, secret scan) was clean on the same code.

## Critical tests, three rounds

Round 1 is the `make test` run above. Rounds 2 and 3 ran only the critical test classes. This
milestone added `DroppedConnectionIT`: the client hangs up after sending, then retries.

| Test | Round 1 | Round 2 | Round 3 |
|---|---|---|---|
| `SameKeyConcurrencyIT` | pass | pass | pass |
| `RandomTransfersIT` | pass | pass | pass |
| `OverdraftRaceIT` | pass | pass | pass |
| `LostResponseIT` | pass | pass | pass |
| `DroppedConnectionIT` | pass | pass | pass |
| `CrashRecoveryIT`: kills leaving everything / nothing / part | 13 / 14 / 0 | 12 / 15 / 0 | 16 / 11 / 0 |
| `RandomOperationsIT`: operations in 2,200 sequences | 41,583, pass | 42,292, pass | 42,919, pass |

The random sequences now include holds, captures, releases, refunds, fees and expiry. After every
step, the result and all balances are compared with a separately written model of the ledger.

## Fresh clone: `make run`, then `make demo`

Run twice in a row. Both ended with exit code 0. The first:

```
                                                        Alice     held      Bob
Alice, Bob and Olivia sign in through Keycloak             +0        0       +0
Alice deposits 10000                                   +10000        0       +0
Alice sends Bob 2500                                    +7500        0    +2500
The same request arrives again, with the same key       +7500        0    +2500
    Both answers name transfer 01a2c83d-ecbd-7dc1-9c2f-5250d2f5ecb8.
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

Balances now: Alice 8000, Bob 2000. Every step was checked.
```

## Tests that were shown to fail

A test that can't fail proves nothing, so protections were removed on purpose, one at a time, and the
tests had to notice. For the endpoints, ownership, dropped connections, limits and logs, 59 planted
bugs were all caught. So were 2 in the reconciliation schedule and 3 in the rules about own entries
and the number of holds. Each security fix was removed as well, and its test failed.

## Security review

[Findings and what was done](security-review.md).
