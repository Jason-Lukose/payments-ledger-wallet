# Security review, Milestone 2

- **Date:** 2026-12-30
- **Commit reviewed:** `a34d4b1`
- **Who:** a separate AI agent (Claude) that had not written the code. Not a professional audit.
- **How:** reading the code, and attacking a running copy

**Result:** no critical or high findings. It found no way to read or move someone else's money, or to
move money twice.

| Finding | Severity | What was done | Proof |
|---|---|---|---|
| A few very slow requests used every server thread, without signing in | Medium | Each request has its own virtual thread | `SlowClientIT` |
| The application was given a database superuser's password | Medium | Neither of its two roles is a superuser, and it never sees that password | `SchemaIT` |
| An operator could pay someone and take the money back | Low | Refused with `OWN_ENTRY_REVERSAL` | `ReversalIT` |
| A stranger could bury a payee's holds under hundreds of tiny ones | Low | 10 active holds per payer and payee | `HoldServiceIT` |
| Two quick wrong passwords locked a user out | Low | Only five wrong ones do now. Some lockout is needed against guessing | `SignInIT` |
| Tokens with made-up key names made the API ask Keycloak every time | Low | At most twice in 10 seconds | `UnknownKeyIT` |
| A frozen database kept requests waiting over a minute | Low | `503` within about 15 seconds | `FrozenDatabaseIT` |
| The demo passwords are public | Low | Accepted while everything listens on this machine only. Must change before Milestone 3 connects a phone | |

## Accepted

- A signed-in user can find out whether a username exists. Paying someone needs that.
- Rate limits are kept in memory.
- Reusing an old refresh token ends that token, but not the browser's sign-in at Keycloak. The iOS app
  will use a private browser session and end it at sign-out.
- The API holds the password of `ledger_owner`, which can change tables. Running migrations as a
  separate step would remove it.

## Not covered

Packages inside the container images, Maven plugins, HTTPS (there is none yet), and load at full scale.
