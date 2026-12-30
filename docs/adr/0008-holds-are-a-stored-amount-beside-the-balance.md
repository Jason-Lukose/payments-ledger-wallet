# 8. A hold is a stored amount beside the balance

Date: 2026-12-30. Status: accepted. Builds on [6](0006-hold-funds-during-review.md).

## Context
Held money must not be spent twice, including by two requests at the same moment.

## Options
- **Add up the active holds on every payment:** nothing extra to keep in step, but every payment reads
  more rows, and PostgreSQL can't check the total with a simple rule.
- **Post holds to the journal:** the journal would then record money that never moved.
- **Store the held amount in the balance row.**

## Decision
Store it. Available = posted − held, and a database check keeps held between zero and the balance.
Holds change under the same row lock as payments, so a hold and a transfer can't both take the last
cent.

- The payer creates a hold. Only the payee captures or releases it.
- A capture happens once, for all or part. The rest is released.
- A hold expires after 7 days. That is checked when it is used, so a late cleanup job can't let an
  expired hold through.
- One payer can have 10 active holds for the same payee. Otherwise a stranger could bury someone's
  real holds under hundreds of one-cent ones.

The limit of 10 is a rule against abuse, not a ledger rule, so only Java enforces it. It is still
exact, because it is checked while the payer's balance is locked.

## Downside accepted
- The held amount is a second stored number that can drift. Reconciliation recalculates it.
- Until the cleanup job runs, the money of an expired hold still can't be spent.
