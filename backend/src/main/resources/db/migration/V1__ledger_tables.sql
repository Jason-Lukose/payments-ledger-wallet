-- Ledger tables. Kinds, types and directions are text + CHECK rather than enums, so a later
-- migration can change the allowed set by replacing one constraint.
--
-- Sign convention, everywhere: balance = credits - debits. Customer balances are positive, the
-- TEST_FUNDING account goes negative, and all balances in one currency sum to zero.

CREATE TABLE accounts (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  owner_id uuid,
  kind text NOT NULL CHECK (kind IN ('CUSTOMER', 'SYSTEM')),
  -- Stable name that code uses to find a system account.
  code text,
  currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  allow_negative boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT accounts_customer_shape CHECK (
    kind <> 'CUSTOMER' OR (owner_id IS NOT NULL AND code IS NULL AND NOT allow_negative)),
  CONSTRAINT accounts_system_shape CHECK (
    kind <> 'SYSTEM' OR (owner_id IS NULL AND code IS NOT NULL)),
  UNIQUE (code, currency),
  -- Targets for composite foreign keys, so copies of these columns cannot disagree.
  UNIQUE (id, currency),
  UNIQUE (id, currency, allow_negative)
);

-- Stored balance, locked and updated in the money transaction. allow_negative is copied from the
-- account because a CHECK can only see its own row.
CREATE TABLE account_balances (
  account_id uuid PRIMARY KEY,
  currency char(3) NOT NULL,
  allow_negative boolean NOT NULL DEFAULT false,
  balance_minor bigint NOT NULL DEFAULT 0,
  updated_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (account_id, currency, allow_negative)
    REFERENCES accounts (id, currency, allow_negative),
  CONSTRAINT account_balances_not_negative CHECK (allow_negative OR balance_minor >= 0)
);

CREATE TABLE journal_entries (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  type text NOT NULL CHECK (type IN ('DEPOSIT', 'TRANSFER', 'REVERSAL')),
  currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  -- Unique: an entry can be reversed only once, even by two simultaneous requests.
  reverses_entry_id uuid UNIQUE,
  -- The creating transaction. Postings are accepted only from that same transaction.
  created_xid xid8 NOT NULL DEFAULT pg_current_xact_id(),
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, currency),
  FOREIGN KEY (reverses_entry_id, currency) REFERENCES journal_entries (id, currency),
  CONSTRAINT journal_entries_reversal_link CHECK (
    (type = 'REVERSAL') = (reverses_entry_id IS NOT NULL)),
  CONSTRAINT journal_entries_not_self_reversal CHECK (reverses_entry_id <> id)
);

CREATE TABLE postings (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  entry_id uuid NOT NULL,
  account_id uuid NOT NULL,
  direction text NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  -- Both keys include currency, so a posting cannot mix currencies with its entry or account.
  FOREIGN KEY (entry_id, currency) REFERENCES journal_entries (id, currency),
  FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency)
);

-- Account history and reconciliation.
CREATE INDEX postings_account_id_id_idx ON postings (account_id, id);
-- The balanced-entry check reads one entry's postings at every commit.
CREATE INDEX postings_entry_id_idx ON postings (entry_id);

CREATE TABLE transfers (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  from_account_id uuid NOT NULL,
  to_account_id uuid NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  -- Rejected transfers move nothing and are recorded only in idempotency_keys.
  status text NOT NULL CHECK (status IN ('COMPLETED')),
  entry_id uuid NOT NULL UNIQUE,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (from_account_id, currency) REFERENCES accounts (id, currency),
  FOREIGN KEY (to_account_id, currency) REFERENCES accounts (id, currency),
  FOREIGN KEY (entry_id, currency) REFERENCES journal_entries (id, currency),
  CONSTRAINT transfers_distinct_accounts CHECK (from_account_id <> to_account_id)
);

-- The row is inserted first in the money transaction, so a simultaneous duplicate waits on the
-- primary key. The result is filled in before that same transaction commits.
CREATE TABLE idempotency_keys (
  caller_id uuid NOT NULL,
  idempotency_key text NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  operation text NOT NULL,
  request_hash bytea NOT NULL CHECK (octet_length(request_hash) = 32),
  result jsonb,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (caller_id, idempotency_key)
);

WITH funding AS (
  INSERT INTO accounts (kind, code, currency, allow_negative)
  VALUES ('SYSTEM', 'TEST_FUNDING', 'USD', true)
  RETURNING id, currency, allow_negative
)
INSERT INTO account_balances (account_id, currency, allow_negative)
SELECT id, currency, allow_negative FROM funding;

-- Runtime role: the minimum. Column lists keep the database-assigned columns (created_at,
-- created_xid, starting balance) out of the application's reach. Leaving code and allow_negative
-- off the account inserts means it cannot create system or overdraftable accounts.
GRANT USAGE ON SCHEMA public TO ledger_app;
GRANT SELECT
  ON accounts, account_balances, journal_entries, postings, transfers, idempotency_keys
  TO ledger_app;
GRANT INSERT (id, owner_id, kind, currency) ON accounts TO ledger_app;
GRANT INSERT (account_id, currency) ON account_balances TO ledger_app;
GRANT UPDATE (balance_minor, updated_at) ON account_balances TO ledger_app;
GRANT INSERT (id, type, currency, reverses_entry_id) ON journal_entries TO ledger_app;
GRANT INSERT (entry_id, account_id, direction, amount_minor, currency) ON postings TO ledger_app;
GRANT INSERT (id, from_account_id, to_account_id, amount_minor, currency, status, entry_id)
  ON transfers TO ledger_app;
GRANT INSERT (caller_id, idempotency_key, operation, request_hash) ON idempotency_keys TO ledger_app;
GRANT UPDATE (result) ON idempotency_keys TO ledger_app;
