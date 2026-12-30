# Plan: Milestone 2, Secure API

**Status: approved on 2026-12-29, including B1 to B8. Built by 2026-12-30.**

**Goal:** a signed-in user can use the ledger over HTTP, can only touch their own money, and gets clear
errors. The ledger gains holds, refunds and fees.

**Covers:** L-05, L-06 (the rest), L-08, L-09, L-11, L-12, L-18, L-19, L-20.

**Not in this milestone:** the iOS app (3), fraud rules, review queue and Kafka (4), load tests (5).
Monthly statements (L-07, a SHOULD) are proposed for Milestone 4.

## Decisions already made

| Question | Decision |
|---|---|
| Who controls a hold | The payer creates it. The payee captures up to that amount, or releases it. It expires after 7 days. |
| Who refunds | The recipient of the original transfer. Partial refunds are allowed, up to the original amount. |
| How a sender names a recipient | Exact username, which returns a display name to confirm |
| Where users come from | Demo users imported into Keycloak. A USD wallet is created at first sign-in. |

Decided during the build, after the security review:

| Question | Decision |
|---|---|
| Can an operator reverse an entry of their own account? | No. Someone else has to. |
| How many holds can one payer have for the same payee? | 10 active at a time. |

## Assumptions to confirm

Approving this plan approves these. Say which ones to change.

| # | Assumption | Why |
|---|---|---|
| B1 | Every funds check, including the existing transfer and reversal checks, uses **available** balance (posted − held). | Otherwise held money could be spent twice. |
| B2 | A capture happens once. Whatever it doesn't take is released. | Several partial captures add states without adding a new idea. |
| B3 | A partly refunded transfer can't be reversed, and a reversed one can't be refunded. | Together they could return more than was sent. |
| B4 | A replay returns the same status and body as the first response, rebuilt from the stored result. | One stored copy, so the two can't disagree. |
| B5 | Someone else's account, hold or transfer returns `404`, the same as one that doesn't exist. | A `403` would confirm that it exists. |
| B6 | Money requests are limited per user, in the app's memory. Over the limit returns `429` with `Retry-After`. | Enough for one server. Several servers would need a shared store. |
| B7 | Access tokens last 5 minutes. Reusing an old refresh token is refused. | Short-lived tokens and rotation are L-18. |
| B8 | The transfer fee is a setting, zero by default, and isn't returned by a refund. | Follows A9 from Milestone 1. |

## API

All under `/v1`, all need an access token. **Key** means the `Idempotency-Key` header is required.

| Endpoint | Who | Key |
|---|---|---|
| `GET /me` | Creates the profile and wallet on first use | |
| `GET /recipients/{username}` | Any user; exact match | |
| `GET /accounts/{id}` | Owner; available, pending and posted balance | |
| `GET /accounts/{id}/activity` | Owner; newest first, with a cursor | |
| `POST /deposits` | Owner; test funds | Yes |
| `POST /transfers`, `GET /transfers/{id}` | Sender; both sides can read | Yes for `POST` |
| `POST /transfers/{id}/refunds` | Recipient | Yes |
| `POST /holds`, `GET /holds/{id}` | Payer; both sides can read | Yes for `POST` |
| `GET /holds` | Your own holds, as payer or payee. Added during the build: a payee had no way to find a hold | No |
| `POST /holds/{id}/capture`, `POST /holds/{id}/release` | Payee | Yes |
| `POST /entries/{id}/reversal` | Operator role only | Yes |

Errors use the standard `application/problem+json` format plus a stable `code`:

| Status | Used for |
|---|---|
| 400 | Malformed request, or a missing key |
| 401 / 403 | Not signed in / missing the operator role |
| 404 | Missing, or not yours |
| 409 | The same request is still in progress |
| 422 | Refused by a rule, such as `INSUFFICIENT_FUNDS`, or a key reused for a different request |
| 429 | Too many requests |

## Tools (checked 2026-12-29)

| Tool | Version | Notes |
|---|---|---|
| Keycloak | 26.8.4 | Free, runs in Docker. Realm imported at startup. Rotation and required PKCE are both off by default, so the realm file turns them on. |
| Spring Security resource server | 7.2.1, managed by Spring Boot | The starter is now named `spring-boot-starter-security-oauth2-resource-server`. |
| springdoc | 3.3.1 | Generates the OpenAPI document |
| Bucket4j | 8.24.0 | Rate limiting |

## Tasks

A task is done when its proof passes and is committed.

### Ledger

| # | Task | Proof |
|---|---|---|
| 1 | Migration 3: held balance, `holds`, `profiles`, refund links, `CAPTURE`, `REFUND` and `FEE` entries, a `FEE_INCOME` account | `HoldConstraintsIT`: raw SQL can't make available balance negative, capture more than the hold, or reopen a finished hold |
| 2 | Holds: create, capture, release, expire. All funds checks use available balance | `HoldServiceIT`: partial capture, double capture, capture after expiry, spending held money, and capture racing release |
| 3 | Refunds | `RefundIT`: partial, exact total, one cent over, simultaneous refunds, refund against reversal |
| 4 | Fees | `FeeIT`: zero by default; a set fee is charged with the transfer or not at all |
| 5 | Reconciliation covers holds, refunds and fees | `ReconciliationIT`: each new difference is reported |
| 6 | Add the new operations to the random-sequence model | `RandomOperationsIT`: each new operation occurs, and planted bugs are caught |

### Security

| # | Task | Proof |
|---|---|---|
| 7 | Keycloak in `compose.yaml` with an imported realm: public client, required PKCE (S256), rotation, demo users, operator role | `SignInIT` against real Keycloak: sign-in works; missing PKCE, a reused refresh token and password-only sign-in are refused |
| 8 | API accepts only valid tokens for this service; everything is refused by default | `TokenIT`: missing, expired, wrong issuer, wrong audience and bad signature all return `401` |
| 9 | Profile and wallet at first sign-in; username lookup | `ProfileIT`: 20 simultaneous first requests create one wallet; lookup reveals only a display name |

### API

| # | Task | Proof |
|---|---|---|
| 10 | Error format and status mapping | `ErrorFormatIT`: every result code has a status, and no error contains a stack trace or account data |
| 11 | Money endpoints with the required key | `MoneyApiIT`: each endpoint, replay, reused key, missing key |
| 12 | Balances and paginated activity | `ActivityIT`: no gaps or repeats while new transfers arrive |
| 13 | Ownership | `OwnershipIT`: for **every** endpoint, user A can't read or move user B's money. The test lists endpoints from the application, so a new one without a check fails |
| 14 | Rate limit | `RateLimitIT`: over the limit returns `429` and moves nothing; other users are unaffected |
| 15 | Logs hold no tokens, keys or personal data | `LogPrivacyIT`: searches captured logs after real requests |
| 16 | OpenAPI document, committed | `OpenApiIT`: fails when the committed file differs from the application |

### Finish

| # | Task | Proof |
|---|---|---|
| 17 | Lost response over HTTP: the client drops the connection after sending | `DroppedConnectionIT`: retry returns the original, money moved once |
| 18 | `make run` starts the API; `make demo` signs in and plays the story over HTTP | Output shows the duplicate moving money once, and user B refused |
| 19 | ADRs, README, acceptance map | Every named test exists and passes |
| 20 | Independent security review, then fixes | Findings listed with what was done |
| 21 | Fresh clone, and three rounds of the critical tests | Raw output in `docs/results/milestone-2/` |

As in Milestone 1, the important tests are also shown failing with their protection removed.

## Order and parallel work

| Wave | Tasks | How |
|---|---|---|
| 1 | 1 / 7 | Two agents: migration, Keycloak |
| 2 | 2, 3, 4 in order / 8, 9, 10 in order | Two agents: ledger services, web security |
| 3 | 5 and 6 / 11, 12, 16 / 14, 15 | Three agents |
| 4 | 13 / 17 / 18 | Three agents |
| 5 | 20, then 19 and 21 | Independent reviewer, then one agent |

Each wave gets its own pull request, merged with a merge commit after your approval.

## Key design choices and what they cost

| Choice | Alternative | Downside accepted |
|---|---|---|
| Stored held amount beside the balance, with a database check | Add up active holds each time | A second stored number that reconciliation must check |
| Expiry checked when a hold is used, plus a cleanup job | Rely on the job | Money stays held until the job runs, even though capture is already refused |
| Checks in the service, with the caller's id taken only from the token | Checks in URL rules | Every service method must take the caller, so task 13 tests every endpoint |

## Risks

- **Existing checks change.** Task 2 edits the transfer and reversal funds checks. All Milestone 1 tests
  must still pass.
- **Stateless tokens.** After sign-out, an access token still works until it expires, up to 5 minutes.
- **Local HTTP only.** Traffic between the app and server isn't encrypted on one machine. Milestone 3
  must settle this before a physical iPhone connects.
