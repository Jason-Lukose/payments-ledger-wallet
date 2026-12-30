# 9. Refunds and reversals are different operations

Date: 2026-12-30. Status: accepted. Builds on [5](0005-reversals-never-overdraw.md).

## Context
Both send money back. One is a person's choice, and the other corrects a mistake.

## Options
- **One operation with a flag:** less code, but the rules for who may do it and how much would hide
  behind the flag.
- **Two operations.**

## Decision

| | Refund | Reversal |
|---|---|---|
| Who | The person who received the transfer | An operator, for money that isn't theirs |
| How much | Any part, several times, up to the original amount | Exactly the original entry, once |
| Meaning | A new payment back | The entry should not have happened |

A transfer that was partly refunded can't be reversed, and a reversed one can't be refunded. Together
they could return more than was sent.

An operator can't reverse an entry of their own account (`OWN_ENTRY_REVERSAL`). Otherwise they could
pay for something and take the money back.

## Downside accepted
- A mistake that involves the only operator can't be reversed until there is a second one.
- The transfer fee is a separate entry. Neither a refund nor a reversal of the transfer returns it.
- Captured holds can't be refunded, only reversed.
