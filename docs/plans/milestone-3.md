# Plan: Milestone 3, iOS app

**Status: approved on 2026-12-30, including C1 to C7. In progress.**

**Goal:** someone can sign in on an iPhone simulator, see their money, and send some. If the connection
drops after they tap Send, or the app is killed, the money still moves exactly once, and the app never
claims to know something it doesn't.

**Covers:** M-01 to M-04, M-06 to M-16, and the Face ID and sign-out parts of M-05. This completes the
MVP, except on a real iPhone.

**Not in this milestone**

| What | When |
|---|---|
| A physical iPhone, HTTPS, and new demo passwords | 5. The definition of done still requires it |
| Launch time and scrolling measurements (M-17) | 5, because the target is for a real iPhone |
| Device list and "sign out everywhere" (rest of M-05) | 4, where fraud rules need to know devices anyway |
| Widget and notifications (M-18, optional) | Not planned |

## Decisions already made

| Question | Decision |
|---|---|
| Real iPhone or simulator? | Simulator only for now. The backend stays reachable from this Mac only. |
| Which money actions does the app have? | Send, and add test money. Held money shows on Home. Refunds and holds stay API-only. |
| When is Face ID or the passcode asked for? | Above $50. Adjustable in Settings; raising the limit also asks. |

## Assumptions

Confirmed when the plan was approved.

| # | Assumption | Why |
|---|---|---|
| C1 | While one payment's result is unknown, the app doesn't start another. | Someone who isn't sure often pays again. That would be a new key, so the server couldn't stop it. |
| C2 | An unfinished payment can't be cancelled, and survives sign-out. It is only ever retried as the person who made it. | It may already have happened. Keys belong to one user, so sending it as someone else would be a second payment. |
| C3 | Signing out deletes tokens and cached balances and activity from the phone. | The next person to sign in must not see them. |
| C4 | A sign-in lasts 8 hours. Today it ends after 30 idle minutes. | Otherwise a password is needed almost every time the app opens. 8 hours is already the maximum. |
| C5 | iPhone only, iOS 26 or later. | Covers the current and previous iOS. |
| C6 | No third-party code in the app. | About eight endpoints and one sign-in flow; Apple's frameworks cover them. |
| C7 | A phone with no passcode can't send above the limit. | There is nothing to check. The app says why. |

## Changes needed in the backend

The app needs two things that the API doesn't have:

| Need | Change |
|---|---|
| Filters on activity (M-04) | `GET /accounts/{id}/activity` takes a `type`. Filtering on the phone would only search the pages it has loaded. |
| Status history on the detail screen (M-04) | `GET /transfers/{id}` and `GET /holds/{id}` return dated events, such as sent, refunded and reversed. |

Both only read data, and need no change to how money moves.

## How a payment works in the app

```mermaid
stateDiagram-v2
    [*] --> Review: recipient and amount chosen
    Review --> Saved: confirm, then Face ID if above the limit
    Saved --> Sending: the key is on disk
    Sending --> Done: 200
    Sending --> Refused: a rule said no
    Sending --> Checking: no answer, or 409, 429, 500, 503
    Checking --> Sending: same key, after a wait
    Done --> [*]
    Refused --> [*]
```

- The key and the payment are saved **before** the first request. After a crash or restart, the app
  finds them and continues with the same key.
- "Checking status" means what it says: the payment may or may not have happened. Only the server's
  answer for that key ends it.
- An error about the connection, sign-in or rate limit says nothing about the payment. If an earlier
  attempt may have arrived, the result stays unknown.
- A `401` refreshes the token and sends the same key again.

## Tools (checked 2026-12-30)

| Tool | Version | Notes |
|---|---|---|
| Xcode, iOS SDK | 27.3 | Installed, with an iOS 27.3 simulator |
| Swift | 6.4.4 | Swift 6 language mode, so data races are compile errors |
| `swift format` | Included with Xcode | No separate formatter or linter |
| Swift Testing | Included | Since Xcode 27.3 it can also run UI tests. The requirements name XCUITest: the UI tests still use its automation, so this changes only how they are written |
| GitHub Actions | `xcode-27` runner | Free for public repositories. There is no `macos-27` label. In mid-December its default was Xcode 27.1, so the version must be selected |
| Keycloak | 26.8.4 | Still the latest. Includes this month's fix for a high-severity denial of service (CVE-2026-112206) |

**Outdated or impossible in the requirements:** nothing blocks this milestone. A free Apple account still
works for a real iPhone, but the app must be reinstalled every 7 days.

## Structure

| Part | Location | Role |
|---|---|---|
| App | `ios/LedgerWallet/` | SwiftUI screens and app startup only |
| Logic | `ios/WalletKit/`, a local Swift package | Money, API client, sign-in, payments, storage, and the state of each screen. No views, so it is tested without the UI |
| Fake server | `ios/`, test code only | Answers like the API, and can lose answers on purpose |

| Data | Where | Why |
|---|---|---|
| Tokens | Keychain, this device only | M-11. Cleared at the first launch after a reinstall, because Keychain items outlive the app |
| Unfinished payments, cached balance and activity | SwiftData | Must survive a restart |
| Web responses | Not cached | Otherwise balances would also be on disk in URLSession's own cache |

## Tasks

A task is done when its proof passes and is committed.

### Foundation

| # | Task | Proof |
|---|---|---|
| 1 | Activity filter and status history in the API | `ActivityIT`: every page size gives the same filtered list. `MoneyApiIT`: events after refund, capture and reversal. `OwnershipIT` still passes |
| 2 | Xcode project, `WalletKit`, `make ios-test`, `make ios-lint`, CI job | CI builds and tests the app on every pull request |
| 3 | Money: whole cents, formatted and typed by locale | `MoneyTests`: US, German, Arabic and Japanese formats, largest amount, too many decimals. The lint fails if an amount is a `Double` |
| 4 | API client: requests, error codes, timeouts | `APIClientTests`: every error code in `openapi.json` is handled, unknown values don't crash, and every field the app reads exists in `openapi.json` |

### Sign-in

| # | Task | Proof |
|---|---|---|
| 5 | Sign in with the system browser sheet and PKCE; private browser session | `SignInTests`: a wrong `state`, a cancelled sheet, an error from Keycloak. A real sign-in against Keycloak in the simulator |
| 6 | Token store in Keychain | `TokenStoreTests` in the simulator: saved, replaced, deleted, not synced, and gone after a reinstall |
| 7 | One refresh when many requests fail together (M-12) | `SessionTests`: 20 simultaneous `401`s cause one refresh. No network keeps the user signed in; a refused refresh asks for sign-in |
| 8 | Sign out ends the Keycloak session too | The old refresh token is refused afterwards. Offline, the phone's tokens are still deleted |

### Payments

| # | Task | Proof |
|---|---|---|
| 9 | Save the payment, then send it, and retry with the same key | `PaymentTests`: each arrow in the diagram, and each error code. The saved key is on disk before the first request |
| 10 | Continue after a restart (M-06) | `PaymentRestartTests`: stopped at every step, a new instance ends with one payment |
| 11 | Never retried as another user (C2) | `PaymentOwnerTests`: Alice's payment isn't sent while Bob is signed in |
| 12 | Face ID or passcode above the limit (M-10) | `ApprovalTests`: exactly at, one cent above, cancelled, no passcode, raising the limit |
| 13 | Cache with "last updated", and no new payments offline (M-09) | `CacheTests`: offline shows old data and its time. Another user never sees it |

### Screens

| # | Task | Proof |
|---|---|---|
| 14 | Home: available, held, recent activity, add test money | UI test. Loading, empty, error and offline states in light and dark |
| 15 | Send: recipient, amount, review, result, "checking status" | UI tests: success, insufficient funds, and a lost answer followed by a retry |
| 16 | Activity: pages, filters, detail with history | UI test: scrolls past one page, filters, opens a detail |
| 17 | Settings: limit and sign out | UI test: sign-in and sign-out |
| 18 | Balances hidden in the app switcher (M-11) | Screenshot of the app switcher in the simulator |
| 19 | VoiceOver, Dynamic Type, dark mode (M-14) | Xcode's accessibility audit in the UI tests for every screen, and the largest text size. Layout checked on the smallest iPhone and on iPhone Duo, open and closed |

### Finish

| # | Task | Proof |
|---|---|---|
| 20 | The whole story against the real backend: a proxy forwards Send, drops the answer, and the app is killed and reopened | `make ios-e2e`: one transfer in the ledger, and the app shows it. Reconciliation is clean |
| 21 | Recording of task 20 | Video in `docs/results/milestone-3/`, starting after sign-in so that no password is visible |
| 22 | Independent security review of the app, then fixes | Findings listed with what was done |
| 23 | ADRs, README, acceptance map, `CLAUDE.md` | Every named test exists and passes |
| 24 | Fresh clone, and three rounds of the payment and end-to-end tests | Raw output in `docs/results/milestone-3/` |

As before, the important tests are also shown failing with their protection removed. At least: a new key
on each retry, saving after sending, treating a timeout as a failure, and refreshing once per request.

## Order and parallel work

| Wave | Tasks | How |
|---|---|---|
| 1 | 1 / 2, 3, 4 in order | Two agents: backend, app foundation |
| 2 | 5 to 8 / 9 to 13 | Two agents: sign-in, payments |
| 3 | 14 and 17 / 15 / 16 | Three agents, after I set up the shared styles and navigation |
| 4 | 18, 19, 20, 21 | One agent. Only one can drive the simulator's screen reliably |
| 5 | 22, then 23 and 24 | Independent reviewer, then one agent |

Each wave gets its own pull request, merged with a merge commit after your approval.

## Key design choices and what they cost

| Choice | Alternative | Downside accepted |
|---|---|---|
| Our own small sign-in code on Apple's browser sheet | The AppAuth library | We must get PKCE and `state` right ourselves. The code is short, and tested against real Keycloak |
| API types written by hand, checked against `openapi.json` | Generated code | A new field needs a manual change. The check catches a renamed or missing one |
| UI tests run on this Mac before each merge, against the fake server. GitHub runs only the package and app tests | All UI tests on GitHub | GitHub's Macs kept losing the simulator: 1 to 5 screen tests failed in a run for that reason. The cost: GitHub alone no longer notices a broken screen |
| UI tests use the fake server | The real backend | A difference between the two could hide a bug. The `openapi.json` check and `make ios-e2e`, run on this Mac, cover that. GitHub's Mac runners can't run our Docker containers |
| One unfinished payment at a time (C1) | A queue | During an outage, nothing else can be sent. It couldn't arrive anyway |

## Risks

- **The browser sheet in UI tests** belongs to iOS, not to the app, and may be slow or change. If it is
  unreliable in CI, sign-in is tested in `make ios-e2e` and the other UI tests start signed in.
- **Refresh tokens work once.** If the answer to a refresh is lost, the user has to sign in again. Their
  unfinished payment is kept and continues afterwards.
- **Simulator only.** Face ID, the Keychain and lost connections are simulated. Milestone 5 must repeat
  those checks on a real iPhone.
- **Plain HTTP** is allowed in the debug build, for this Mac only. The release build has no exception, so
  it can't be used until there is HTTPS.
