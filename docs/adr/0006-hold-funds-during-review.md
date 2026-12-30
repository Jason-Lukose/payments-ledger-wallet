# 6. Transfers under review hold the sender's funds

Date: 2026-12-29. Status: accepted. Built in Milestones 2 (holds) and 4 (fraud review).

## Context
A fraud check can answer approve, review, or decline before money moves. A review can take time.

## Options
- **Reserve nothing until a reviewer approves:** simple, but the sender can spend the money meanwhile,
  so an approved transfer can still fail.
- **Hold the funds.**

## Decision
Place an authorization hold. Available balance drops and the amount shows as pending. Approval
captures the hold and declining releases it. Holds will live in their own table, not the journal, so
the journal contains only money that really moved: available = posted − active holds.

## Downside accepted
A sender whose transfer is wrongly flagged can't use that money until someone reviews it.
