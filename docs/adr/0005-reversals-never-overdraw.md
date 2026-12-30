# 5. A reversal never overdraws the recipient

Date: 2026-12-29. Status: accepted.

## Context
Mistakes are fixed with a reversal, and a customer balance can't go below zero. These conflict when
the recipient has already spent the money.

## Options
- **Reject the reversal.**
- **Cover the shortfall from a house loss account:** the sender is repaid at once. This is closer to
  real payment companies, but needs loss accounting and recovery from the recipient.
- **Reverse part of it:** needs a record of what is still owed.

## Decision
Reject with `REVERSAL_INSUFFICIENT_FUNDS` and move nothing. A reversal is always for the full amount,
happens at most once per entry, and can't itself be reversed. Refunds, which may be partial, are a
separate operation in Milestone 2.

## Downside accepted
The sender stays out of pocket until the recipient has enough money and someone tries again.
