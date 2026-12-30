# 1. Explicit SQL through JdbcClient

Date: 2026-12-29. Status: accepted.

## Context
The ledger depends on exact control of row locks, lock order, and the moment each statement runs.

## Options
- **JPA/Hibernate:** common in enterprise Java and less code for simple reads and writes. It decides
  when to send SQL (flushing) and which columns to update (dirty checking).
- **jOOQ:** type-safe SQL, at the cost of generated code and one more tool to learn.
- **Spring `JdbcClient`:** we write the SQL and see every statement.

## Decision
Use `JdbcClient` everywhere. A reader can see each lock and write in the order PostgreSQL gets it.

## Downside accepted
Mapping rows to objects is written by hand, and a mistake in a SQL string is found by a test rather
than the compiler. The project shows no Hibernate experience.
