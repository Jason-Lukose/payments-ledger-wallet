# 10. When something is slow, fail quickly and let the client retry

Date: 2026-12-30. Status: accepted.

## Context
The security review found that a few very slow clients could use up every server thread, and that a
frozen database kept requests waiting for more than a minute.

## Options
- **Wait patiently:** fewer errors, but one slow part eventually stops everything.
- **Queue the work and answer later:** survives long outages, but every payment then needs a "pending"
  state and a way to ask about it.
- **Short limits and a clear answer.**

## Decision

| Slow part | What happens |
|---|---|
| A client that sends its request slowly | It uses only its own virtual thread. Nobody waits for it |
| All 10 database connections busy | `503` after 3 seconds |
| The database stops answering | `503` after 15 seconds |
| Another request holds the same balance or key | `409` after 5 seconds. Nothing was carried out |
| Too many requests from one user | `429` with `Retry-After`. Nothing was carried out |
| Unknown signing keys in tokens | Keycloak is asked at most twice in 10 seconds |

A `503` says that the payment **may or may not** have happened, and to retry with the same key. That is
always safe, because the key commits with the money ([4](0004-idempotency-in-the-money-transaction.md)).

## Downside accepted
- A payment that would have finished in 16 seconds is reported as unknown.
- Rate limits are kept in memory. They reset at a restart and aren't shared between servers.
- Slow clients can still use up the server's connections (8,192). Before the API is reachable from
  other machines, it needs a limit per address in front of it.
