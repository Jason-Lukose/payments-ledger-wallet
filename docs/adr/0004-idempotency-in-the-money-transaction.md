# 4. The idempotency key commits with the money

Date: 2026-12-29. Status: accepted.

## Context
A phone can lose the response after the server commits. It must be able to send the same request again
without moving money twice, even if both copies arrive together.

## Options
- **Separate "in progress" record, committed first:** duplicates get an instant answer, but a crash
  leaves a stuck record that needs a timeout and a cleanup job.
- **A cache such as Redis:** fast, but the key and the money can't commit together.
- **Key, money and result in one PostgreSQL transaction.**

## Decision
The first statement of every money transaction inserts the key. Its primary key makes a simultaneous
duplicate wait. When the first request commits, the duplicate returns the stored result; if the first
rolls back, the duplicate does the work.

- Keys belong to one caller, so nobody can read another user's result.
- A SHA-256 hash of the request is stored. The same key with a different request is refused.
- Business rejections, such as insufficient funds, are stored and replayed. Trying again later is a
  new request with a new key. Infrastructure failures are rolled back and not stored.
- Keys never expire, because the rule is that a key can *never* move money twice.

## Downside accepted
A waiting duplicate holds a database connection for as long as the first request runs, up to the lock
timeout. The key table grows forever.
