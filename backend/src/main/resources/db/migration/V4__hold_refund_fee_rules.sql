-- Rules for holds, refunds, fees and reversals that a constraint cannot express. As in V2, triggers
-- also apply to the table owner, and every function pins search_path with pg_temp last.
--
-- Custom SQLSTATEs, continuing V2's list. Never reuse one.
--   LG006  hold inserted already finished, changed other than from ACTIVE to one finished state,
--          deleted or truncated
--   LG007  hold captured after it expired, or marked EXPIRED before it did
--   LG008  capture, refund or fee linked to a journal entry of another type
--   LG009  refunds of a transfer add up to more than the transfer
--   LG010  transfer both refunded and reversed
--   LG011  reversal of an entry that cannot be reversed (REVERSAL or REFUND)
--   LG012  refund or reversal outside READ COMMITTED isolation
--
-- V2's LG003 also covers refunds and transfer_fees, which are append-only.

-- Entries never change, so a plain read cannot go stale.
CREATE FUNCTION require_entry_type(entry uuid, expected text) RETURNS void
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.journal_entries WHERE id = entry AND type = expected
  ) THEN
    RAISE EXCEPTION 'journal entry % is not a % entry', entry, expected USING ERRCODE = 'LG008';
  END IF;
END;
$$;

-- An UPDATE waits for the row lock before this runs, so OLD is the latest committed row and two
-- simultaneous captures cannot both see ACTIVE.
CREATE FUNCTION guard_hold() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
  outcome text[] := ARRAY['status', 'captured_minor', 'capture_entry_id', 'finished_at'];
BEGIN
  IF TG_OP IN ('DELETE', 'TRUNCATE') THEN
    RAISE EXCEPTION '% on holds is not allowed', TG_OP USING ERRCODE = 'LG006';
  END IF;

  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'ACTIVE' THEN
      RAISE EXCEPTION 'a hold must start ACTIVE' USING ERRCODE = 'LG006';
    END IF;
    RETURN NEW;
  END IF;

  IF OLD.status <> 'ACTIVE'
      OR NEW.status = 'ACTIVE'
      OR (to_jsonb(NEW) - outcome) IS DISTINCT FROM (to_jsonb(OLD) - outcome) THEN
    RAISE EXCEPTION 'hold % only allows finishing once, from ACTIVE', OLD.id
      USING ERRCODE = 'LG006';
  END IF;

  -- The clock, not now(): now() is when the transaction began, so one that then waited for a lock
  -- could capture long after the deadline.
  IF (NEW.status = 'CAPTURED' AND clock_timestamp() >= OLD.expires_at)
      OR (NEW.status = 'EXPIRED' AND clock_timestamp() < OLD.expires_at) THEN
    RAISE EXCEPTION 'hold % cannot become %: it expires at %', OLD.id, NEW.status, OLD.expires_at
      USING ERRCODE = 'LG007';
  END IF;

  -- Without an entry, the holds_capture_shape constraint gives the clearer error.
  IF NEW.capture_entry_id IS NOT NULL THEN
    PERFORM public.require_entry_type(NEW.capture_entry_id, 'CAPTURE');
  END IF;

  NEW.finished_at := now();
  RETURN NEW;
END;
$$;

CREATE TRIGGER holds_finish_once
  BEFORE INSERT OR UPDATE ON holds
  FOR EACH ROW EXECUTE FUNCTION guard_hold();

CREATE TRIGGER holds_keep
  BEFORE DELETE OR TRUNCATE ON holds
  FOR EACH STATEMENT EXECUTE FUNCTION guard_hold();

-- Refunds and reversals of the same transfer take turns, so that each one's check sees the other's
-- committed row. Both must call this in a statement of its own, before the check.
--
-- READ COMMITTED is required because there each statement gets a new snapshot, taken here after the
-- lock is granted. At higher levels the snapshot is as old as the transaction, and the check would
-- silently miss a refund committed during the wait.
--
-- An advisory lock, because ledger_app has no UPDATE privilege on transfers and so cannot lock the
-- row. The service locks the balances first, and simultaneous refunds and reversals of one transfer
-- need the same balances, so they already queue there. This lock then waits for nothing and cannot
-- form a deadlock with them. Two entries whose hashes collide would only take turns needlessly.
CREATE FUNCTION lock_entry_corrections(entry uuid) RETURNS void
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  IF current_setting('transaction_isolation') <> 'read committed' THEN
    RAISE EXCEPTION 'refunds and reversals need READ COMMITTED isolation'
      USING ERRCODE = 'LG012';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended(entry::text, 0));
END;
$$;

-- Runs after the insert, so the total includes the new row and any others from the same statement.
CREATE FUNCTION assert_refund_allowed() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
  original public.transfers;
  refunded numeric;
BEGIN
  PERFORM public.require_entry_type(NEW.entry_id, 'REFUND');

  SELECT * INTO STRICT original FROM public.transfers WHERE id = NEW.transfer_id;
  PERFORM public.lock_entry_corrections(original.entry_id);

  IF EXISTS (
    SELECT 1 FROM public.journal_entries WHERE reverses_entry_id = original.entry_id
  ) THEN
    RAISE EXCEPTION 'transfer % was reversed and cannot be refunded', original.id
      USING ERRCODE = 'LG010';
  END IF;

  SELECT sum(amount_minor) INTO refunded FROM public.refunds WHERE transfer_id = original.id;
  IF refunded > original.amount_minor THEN
    RAISE EXCEPTION 'refunds of transfer % would total %, more than its amount %',
        original.id, refunded, original.amount_minor
      USING ERRCODE = 'LG009';
  END IF;
  RETURN NULL;
END;
$$;

CREATE TRIGGER refunds_within_transfer
  AFTER INSERT ON refunds
  FOR EACH ROW EXECUTE FUNCTION assert_refund_allowed();

CREATE FUNCTION assert_reversal_allowed() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
  original_type text;
BEGIN
  SELECT type INTO STRICT original_type
    FROM public.journal_entries
   WHERE id = NEW.reverses_entry_id;
  -- Undoing a refund would leave its row in refunds, counting money that was no longer returned.
  IF original_type IN ('REVERSAL', 'REFUND') THEN
    RAISE EXCEPTION 'a % entry cannot be reversed', original_type USING ERRCODE = 'LG011';
  END IF;

  PERFORM public.lock_entry_corrections(NEW.reverses_entry_id);
  IF EXISTS (
    SELECT 1
      FROM public.refunds r
      JOIN public.transfers t ON t.id = r.transfer_id
     WHERE t.entry_id = NEW.reverses_entry_id
  ) THEN
    RAISE EXCEPTION 'journal entry % was refunded and cannot be reversed', NEW.reverses_entry_id
      USING ERRCODE = 'LG010';
  END IF;
  RETURN NULL;
END;
$$;

CREATE TRIGGER journal_entries_reversal_allowed
  AFTER INSERT ON journal_entries
  FOR EACH ROW WHEN (NEW.type = 'REVERSAL')
  EXECUTE FUNCTION assert_reversal_allowed();

CREATE FUNCTION assert_fee_entry() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp
AS $$
BEGIN
  PERFORM public.require_entry_type(NEW.entry_id, 'FEE');
  RETURN NULL;
END;
$$;

CREATE TRIGGER transfer_fees_entry_type
  AFTER INSERT ON transfer_fees
  FOR EACH ROW EXECUTE FUNCTION assert_fee_entry();

CREATE TRIGGER refunds_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON refunds
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER transfer_fees_append_only
  BEFORE UPDATE OR DELETE OR TRUNCATE ON transfer_fees
  FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
