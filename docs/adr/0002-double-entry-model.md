# 2. Double-entry model with a stored balance

Date: 2026-12-29. Status: accepted.

## Context
Money must never appear or disappear, history must be trustworthy, and reading a balance must be fast.

## Options
- **A balance column only:** simple, but a wrong balance can't be explained or detected.
- **Postings only, balance added up on each read:** always consistent, but slower as history grows,
  and there is no single row to lock when checking funds.
- **Postings plus a stored balance:** fast reads and a row to lock, but two copies of the truth.

## Decision
Every movement is a journal entry with postings whose debits equal its credits. The stored balance is
updated in the same transaction. Balance = credits − debits for every account, so customers are
positive, `TEST_FUNDING` goes negative, and each currency sums to zero.

The rules are enforced in Java for clear errors and in PostgreSQL as a backstop:
- A trigger that runs at commit rejects unbalanced entries.
- Updates and deletes of posted rows are refused.
- Postings can be added only by the transaction that created their entry. Without this, a balanced
  pair could be slipped into old history.
- A `CHECK` stops customer balances going below zero.

## Downside accepted
PostgreSQL doesn't tie the stored balance to the postings, so a bug could make them differ.
Reconciliation recalculates every balance, checks each entry's shape and that exactly one stored
result claims it, and reports differences. It never corrects them, because a
difference means a bug someone must look into. The triggers add work to every entry; the cost will be
measured in Milestone 5.
