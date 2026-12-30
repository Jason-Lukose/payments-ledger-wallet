-- Ledger rules enforced by PostgreSQL itself. Triggers also apply to the table owner, who can
-- still remove or disable them; the runtime role cannot.
--
-- Custom SQLSTATEs (class LG). They are part of the contract with the application: never reuse one.
--   LG001  journal entry has fewer than two postings, or debits differ from credits
--   LG002  posting added outside the transaction that created its journal entry
--   LG003  update, delete or truncate of an append-only table
--   LG004  idempotency record changed other than setting its result once, deleted or truncated
--   LG005  commit with an idempotency record that has no result
--
-- Every function pins search_path with pg_temp last, so a temporary table cannot stand in for a
-- real one.

CREATE FUNCTION assert_entry_balanced() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
  checked_entry uuid;
  posting_count bigint;
  debits numeric;
  credits numeric;
BEGIN
  IF TG_TABLE_NAME = 'postings' THEN
    checked_entry := NEW.entry_id;
  ELSE
    checked_entry := NEW.id;
  END IF;

  -- sum(bigint) is numeric, so large amounts cannot overflow.
  SELECT count(*),
         coalesce(sum(amount_minor) FILTER (WHERE direction = 'DEBIT'), 0),
         coalesce(sum(amount_minor) FILTER (WHERE direction = 'CREDIT'), 0)
    INTO posting_count, debits, credits
    FROM public.postings
   WHERE entry_id = checked_entry;

  IF posting_count < 2 OR debits <> credits THEN
    RAISE EXCEPTION 'journal entry % is not balanced: % postings, debits %, credits %',
        checked_entry, posting_count, debits, credits
      USING ERRCODE = 'LG001';
  END IF;
  RETURN NULL;
END;
$$;

-- Deferred to commit, when the entry is complete. The entry trigger catches an entry with no
-- postings. The posting trigger repeats the check on purpose: after SET CONSTRAINTS ... IMMEDIATE
-- the entry trigger has already run, and a later posting must still be checked.
CREATE CONSTRAINT TRIGGER journal_entries_balanced
  AFTER INSERT ON journal_entries
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

CREATE CONSTRAINT TRIGGER postings_balanced
  AFTER INSERT ON postings
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

-- Overwrites whatever was supplied, so not even the owner can mark an entry as belonging to a
-- future transaction.
CREATE FUNCTION stamp_journal_entry() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  NEW.created_xid := pg_current_xact_id();
  NEW.created_at := now();
  RETURN NEW;
END;
$$;

CREATE TRIGGER journal_entries_stamp
  BEFORE INSERT ON journal_entries
  FOR EACH ROW EXECUTE FUNCTION stamp_journal_entry();

-- Without this, a balanced pair could be appended to history. An entry that is not visible is
-- refused too: letting the foreign key decide would leave a gap if another transaction committed
-- the entry in between. created_at is compared as well because transaction ids start again after a
-- dump and restore into a new cluster, while the start time does not repeat.
CREATE FUNCTION assert_posting_in_entry_transaction() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
      FROM public.journal_entries
     WHERE id = NEW.entry_id
       AND created_xid = pg_current_xact_id()
       AND created_at = now()
  ) THEN
    RAISE EXCEPTION 'postings can only be added by the transaction that created journal entry %',
        NEW.entry_id
      USING ERRCODE = 'LG002';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER postings_only_with_entry
  BEFORE INSERT ON postings
  FOR EACH ROW EXECUTE FUNCTION assert_posting_in_entry_transaction();

-- Posted history is never edited. Mistakes are fixed with a reversal. Accounts are append-only
-- until a story needs to change one.
CREATE FUNCTION reject_change() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  RAISE EXCEPTION '% on % is not allowed: the table is append-only', TG_OP, TG_TABLE_NAME
    USING ERRCODE = 'LG003';
END;
$$;

CREATE TRIGGER accounts_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON accounts
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER journal_entries_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON journal_entries
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER postings_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON postings
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER transfers_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON transfers
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

-- A stored result is what a retry is told happened, so it is written once.
CREATE FUNCTION guard_idempotency_key() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  IF TG_OP <> 'UPDATE' THEN
    RAISE EXCEPTION '% on idempotency_keys is not allowed', TG_OP USING ERRCODE = 'LG004';
  END IF;
  IF OLD.result IS NOT NULL
      OR NEW.result IS NULL
      OR (to_jsonb(NEW) - 'result') IS DISTINCT FROM (to_jsonb(OLD) - 'result') THEN
    RAISE EXCEPTION 'an idempotency record only allows setting its result, once'
      USING ERRCODE = 'LG004';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER idempotency_keys_write_once
  BEFORE UPDATE ON idempotency_keys
  FOR EACH ROW EXECUTE FUNCTION guard_idempotency_key();

CREATE TRIGGER idempotency_keys_keep
  BEFORE DELETE OR TRUNCATE ON idempotency_keys
  FOR EACH STATEMENT EXECUTE FUNCTION guard_idempotency_key();

-- A committed key without a result could never be replayed or retried.
CREATE FUNCTION assert_idempotency_result() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  -- NEW is the row as inserted; read it again to see the result set since.
  IF EXISTS (
    SELECT 1
      FROM public.idempotency_keys
     WHERE caller_id = NEW.caller_id
       AND idempotency_key = NEW.idempotency_key
       AND result IS NULL
  ) THEN
    RAISE EXCEPTION 'idempotency record cannot be committed without a result'
      USING ERRCODE = 'LG005';
  END IF;
  RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER idempotency_keys_have_result
  AFTER INSERT ON idempotency_keys
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_idempotency_result();
