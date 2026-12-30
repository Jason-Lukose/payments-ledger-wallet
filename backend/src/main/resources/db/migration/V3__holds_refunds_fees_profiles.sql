-- Tables for holds, refunds, fees and user profiles. The rules that need triggers are in V4.
--
-- Available balance = balance_minor - held_minor. A hold reserves money without moving it, so holds
-- are not journal entries (ADR 0006).

-- held_minor is a stored copy of the account's ACTIVE holds as payer, like balance_minor is of its
-- postings. The database does not tie the two together; reconciliation compares them.
--
-- PostgreSQL checks a row's constraints in name order. account_balances_not_negative must stay
-- ahead of account_balances_not_overheld, so an overdraft is still reported under its own name.
ALTER TABLE account_balances
  ADD COLUMN held_minor bigint NOT NULL DEFAULT 0,
  ADD CONSTRAINT account_balances_held_not_negative CHECK (held_minor >= 0),
  ADD CONSTRAINT account_balances_no_system_holds CHECK (NOT allow_negative OR held_minor = 0),
  ADD CONSTRAINT account_balances_not_overheld CHECK (
    allow_negative OR held_minor <= balance_minor);

ALTER TABLE journal_entries
  DROP CONSTRAINT journal_entries_type_check,
  ADD CONSTRAINT journal_entries_type_check CHECK (
    type IN ('DEPOSIT', 'TRANSFER', 'REVERSAL', 'CAPTURE', 'REFUND', 'FEE'));

-- More targets for composite foreign keys.
ALTER TABLE accounts ADD UNIQUE (id, owner_id);
ALTER TABLE transfers ADD UNIQUE (id, currency);

CREATE TABLE holds (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  payer_account_id uuid NOT NULL,
  payee_account_id uuid NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  status text NOT NULL DEFAULT 'ACTIVE'
    CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED', 'EXPIRED')),
  -- May be less than amount_minor. The rest goes back to the payer.
  captured_minor bigint,
  capture_entry_id uuid UNIQUE,
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  finished_at timestamptz,
  FOREIGN KEY (payer_account_id, currency) REFERENCES accounts (id, currency),
  FOREIGN KEY (payee_account_id, currency) REFERENCES accounts (id, currency),
  FOREIGN KEY (capture_entry_id, currency) REFERENCES journal_entries (id, currency),
  CONSTRAINT holds_distinct_accounts CHECK (payer_account_id <> payee_account_id),
  CONSTRAINT holds_expire_after_creation CHECK (expires_at > created_at),
  CONSTRAINT holds_captured_within_amount CHECK (captured_minor BETWEEN 1 AND amount_minor),
  CONSTRAINT holds_capture_shape CHECK (
    num_nonnulls(captured_minor, capture_entry_id)
      = CASE status WHEN 'CAPTURED' THEN 2 ELSE 0 END),
  CONSTRAINT holds_finished_shape CHECK ((status = 'ACTIVE') = (finished_at IS NULL))
);

-- The expiry job looks only at active holds, which stay few while finished ones pile up.
CREATE INDEX holds_active_expires_at_idx ON holds (expires_at) WHERE status = 'ACTIVE';
-- Ids are time-ordered (uuidv7), so these also list an account's holds newest first.
CREATE INDEX holds_payer_account_id_id_idx ON holds (payer_account_id, id);
CREATE INDEX holds_payee_account_id_id_idx ON holds (payee_account_id, id);

-- One row per REFUND entry. The amount is copied here because the limit on a transfer's refunds is
-- checked on every insert.
CREATE TABLE refunds (
  id uuid PRIMARY KEY DEFAULT uuidv7(),
  transfer_id uuid NOT NULL,
  entry_id uuid NOT NULL UNIQUE,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (transfer_id, currency) REFERENCES transfers (id, currency),
  FOREIGN KEY (entry_id, currency) REFERENCES journal_entries (id, currency)
);

CREATE INDEX refunds_transfer_id_idx ON refunds (transfer_id);

-- Says which transfer a FEE entry was charged for. The primary key allows one fee per transfer. The
-- amount is only in the entry's postings, because no rule here needs a copy.
CREATE TABLE transfer_fees (
  transfer_id uuid PRIMARY KEY,
  entry_id uuid NOT NULL UNIQUE,
  currency char(3) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (transfer_id, currency) REFERENCES transfers (id, currency),
  FOREIGN KEY (entry_id, currency) REFERENCES journal_entries (id, currency)
);

-- No email or other personal data: Keycloak keeps that.
CREATE TABLE profiles (
  -- The access token's subject, and the owner_id of this user's accounts.
  subject uuid PRIMARY KEY,
  username text NOT NULL UNIQUE CHECK (username ~ '^[a-z0-9_]{3,30}$'),
  display_name text NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
  wallet_account_id uuid NOT NULL UNIQUE,
  created_at timestamptz NOT NULL DEFAULT now(),
  -- Includes the owner, so a profile cannot point at someone else's account. Deferred so that a
  -- first sign-in can insert the profile before the account: simultaneous sign-ins then wait on the
  -- primary key, and only the winner creates a wallet. Accounts cannot be deleted, so a loser that
  -- had already created one would leave it behind.
  FOREIGN KEY (wallet_account_id, subject) REFERENCES accounts (id, owner_id)
    DEFERRABLE INITIALLY DEFERRED
);

-- Collects fees. Unlike TEST_FUNDING it only ever receives money, so it cannot go negative.
WITH income AS (
  INSERT INTO accounts (kind, code, currency, allow_negative)
  VALUES ('SYSTEM', 'FEE_INCOME', 'USD', false)
  RETURNING id, currency, allow_negative
)
INSERT INTO account_balances (account_id, currency, allow_negative)
SELECT id, currency, allow_negative FROM income;

-- Runtime role: the minimum, as in V1. A hold's status is left off the insert (it starts ACTIVE),
-- and finished_at is left off the update because V4 sets it.
GRANT SELECT ON holds, refunds, transfer_fees, profiles TO ledger_app;
GRANT UPDATE (held_minor) ON account_balances TO ledger_app;
GRANT INSERT (id, payer_account_id, payee_account_id, amount_minor, currency, expires_at)
  ON holds TO ledger_app;
GRANT UPDATE (status, captured_minor, capture_entry_id) ON holds TO ledger_app;
GRANT INSERT (id, transfer_id, entry_id, amount_minor, currency) ON refunds TO ledger_app;
GRANT INSERT (transfer_id, entry_id, currency) ON transfer_fees TO ledger_app;
GRANT INSERT (subject, username, display_name, wallet_account_id) ON profiles TO ledger_app;
