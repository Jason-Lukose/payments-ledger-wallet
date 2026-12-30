package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.HoldStatus;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Holds reserve a payer's money for a payee. The payer creates one; only the payee can finish it,
 * by capturing up to the held amount, once, or releasing it. Otherwise it expires. Reserving moves
 * no money, so only a capture has a journal entry.
 *
 * <p>Every path that finishes a hold locks the balances first, then the hold, and only then looks
 * at its status. Whoever gets the payer's balance first decides the outcome.
 *
 * <p>An overdue hold can be neither captured nor released: both answer HOLD_EXPIRED, so a caller
 * hears the same whether or not {@link #expireOverdue} has got to it yet.
 */
@Service
public class HoldService {

  private static final Logger log = LoggerFactory.getLogger(HoldService.class);

  /**
   * Active holds from one payer to one payee. A payee has to act on each one, so without a limit a
   * stranger could bury the real ones under a hundred holds of one cent.
   */
  static final int MAX_ACTIVE_PER_PAYEE = 10;

  /** Only what never changes, so it can be read before locking. An account's owner never does. */
  private record Hold(
      UUID id, UUID payerId, UUID payeeId, UUID payeeOwnerId, Money amount, Instant expiresAt) {}

  private record HoldState(HoldStatus status, boolean overdue) {}

  private final JdbcClient jdbc;
  private final Ledger ledger;
  private final IdempotentExecutor executor;
  private final String holdDuration;

  HoldService(
      JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor, PaymentProperties payments) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.executor = executor;
    this.holdDuration = payments.holdDuration().toString(); // ISO 8601, which PostgreSQL reads
  }

  public MoneyResult create(CreateHoldCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "HOLD",
        List.of(
            command.callerId().toString(),
            command.payerAccountId().toString(),
            command.payeeAccountId().toString(),
            Long.toString(command.amount().minorUnits()),
            command.amount().currency()),
        () -> createLocked(command));
  }

  public MoneyResult capture(CaptureHoldCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "CAPTURE",
        List.of(
            command.callerId().toString(),
            command.holdId().toString(),
            Long.toString(command.amount().minorUnits()),
            command.amount().currency()),
        () -> captureLocked(command));
  }

  public MoneyResult release(ReleaseHoldCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "RELEASE",
        List.of(command.callerId().toString(), command.holdId().toString()),
        () -> releaseLocked(command));
  }

  /**
   * Gives the money of every overdue hold back, each in its own short transaction, and returns how
   * many it expired. Several instances may run this at once: the second to reach a hold finds it
   * finished and skips it. One that fails is logged and left for the next run.
   */
  public int expireOverdue() {
    List<UUID> overdue =
        jdbc.sql(
                """
                SELECT id FROM holds
                 WHERE status = 'ACTIVE' AND expires_at <= clock_timestamp()
                 ORDER BY expires_at
                """)
            .query(UUID.class)
            .list();
    int expired = 0;
    for (UUID holdId : overdue) {
      try {
        if (executor.inTransaction(() -> expireLocked(holdId))) {
          expired++;
        }
      } catch (RuntimeException failure) {
        log.warn("hold {} could not be expired; the next run will try again", holdId, failure);
      }
    }
    return expired;
  }

  private MoneyResult createLocked(CreateHoldCommand command) {
    Money amount = command.amount();
    Map<UUID, LockedAccount> accounts =
        ledger.lock(List.of(command.payerAccountId(), command.payeeAccountId()));

    Optional<Code> refusal =
        PaymentRules.refusal(
            command.callerId(),
            command.payerAccountId(),
            command.payeeAccountId(),
            amount,
            accounts);
    if (refusal.isPresent()) {
      return new Rejected(refusal.get());
    }
    LockedAccount payer = accounts.get(command.payerAccountId());
    LockedAccount payee = accounts.get(command.payeeAccountId());
    // Counted under the payer's lock, which every new hold of this payer needs.
    if (activeHolds(payer.id(), payee.id()) >= MAX_ACTIVE_PER_PAYEE) {
      return new Rejected(Code.TOO_MANY_HOLDS);
    }
    if (payer.available().minorUnits() < amount.minorUnits()) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }

    ledger.reserve(payer.id(), amount);
    // The clock, not now(), which is when the transaction began: it may have waited for a lock.
    return jdbc.sql(
            """
            INSERT INTO holds
              (payer_account_id, payee_account_id, amount_minor, currency, expires_at)
            VALUES (:payer, :payee, :amount, :currency,
                    clock_timestamp() + CAST(:duration AS interval))
            RETURNING id, expires_at
            """)
        .param("payer", payer.id())
        .param("payee", payee.id())
        .param("amount", amount.minorUnits())
        .param("currency", amount.currency())
        .param("duration", holdDuration)
        .query((row, n) ->
            new HoldChanged(
                row.getObject("id", UUID.class),
                HoldStatus.ACTIVE,
                payer.id(),
                payee.id(),
                amount,
                row.getObject("expires_at", OffsetDateTime.class).toInstant()))
        .single();
  }

  /** Overdue ones don't count: the payee sees them as expired already. */
  private int activeHolds(UUID payerId, UUID payeeId) {
    return jdbc.sql(
            """
            SELECT count(*) FROM holds
             WHERE payer_account_id = :payer AND payee_account_id = :payee
               AND status = 'ACTIVE' AND expires_at > clock_timestamp()
            """)
        .param("payer", payerId)
        .param("payee", payeeId)
        .query(Integer.class)
        .single();
  }

  private MoneyResult captureLocked(CaptureHoldCommand command) {
    Money amount = command.amount();
    Optional<Hold> found = findForPayee(command.holdId(), command.callerId());
    if (found.isEmpty()) {
      return new Rejected(Code.HOLD_NOT_FOUND);
    }
    Hold hold = found.get();
    if (!amount.isPositive()) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (!amount.currency().equals(hold.amount().currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    if (amount.minorUnits() > hold.amount().minorUnits()) {
      return new Rejected(Code.CAPTURE_EXCEEDS_HOLD);
    }

    ledger.lock(List.of(hold.payerId(), hold.payeeId()));
    Optional<Code> refusal = refusalToFinish(hold.id());
    if (refusal.isPresent()) {
      return new Rejected(refusal.get());
    }

    // The whole hold, not just the captured part: the rest is released by the same step.
    ledger.unreserve(hold.payerId(), hold.amount());
    UUID entryId =
        ledger.post(JournalEntry.move(EntryType.CAPTURE, hold.payerId(), hold.payeeId(), amount));
    // If the deadline passed since the check above, PostgreSQL refuses this (LG007) and all of it
    // rolls back, the key too. A retry then gets HOLD_EXPIRED.
    jdbc.sql(
            """
            UPDATE holds
               SET status = 'CAPTURED', captured_minor = :amount, capture_entry_id = :entry
             WHERE id = :hold
            """)
        .param("amount", amount.minorUnits())
        .param("entry", entryId)
        .param("hold", hold.id())
        .update();
    return new Completed(entryId, null, hold.payerId(), hold.payeeId(), amount);
  }

  private MoneyResult releaseLocked(ReleaseHoldCommand command) {
    Optional<Hold> found = findForPayee(command.holdId(), command.callerId());
    if (found.isEmpty()) {
      return new Rejected(Code.HOLD_NOT_FOUND);
    }
    Hold hold = found.get();

    ledger.lock(List.of(hold.payerId()));
    Optional<Code> refusal = refusalToFinish(hold.id());
    if (refusal.isPresent()) {
      return new Rejected(refusal.get());
    }

    giveBack(hold, HoldStatus.RELEASED);
    return new HoldChanged(
        hold.id(),
        HoldStatus.RELEASED,
        hold.payerId(),
        hold.payeeId(),
        hold.amount(),
        hold.expiresAt());
  }

  private boolean expireLocked(UUID holdId) {
    Hold hold = find(holdId).orElseThrow();
    ledger.lock(List.of(hold.payerId()));
    // It was overdue when listed and still is; only its status can have changed since.
    if (lockState(holdId).status() != HoldStatus.ACTIVE) {
      return false;
    }
    giveBack(hold, HoldStatus.EXPIRED);
    return true;
  }

  private void giveBack(Hold hold, HoldStatus outcome) {
    ledger.unreserve(hold.payerId(), hold.amount());
    jdbc.sql("UPDATE holds SET status = :status WHERE id = :hold")
        .param("status", outcome.name())
        .param("hold", hold.id())
        .update();
  }

  /** Why the payee can no longer finish this hold. Only meaningful once the payer is locked. */
  private Optional<Code> refusalToFinish(UUID holdId) {
    HoldState state = lockState(holdId);
    if (state.status() == HoldStatus.EXPIRED
        || (state.status() == HoldStatus.ACTIVE && state.overdue())) {
      return Optional.of(Code.HOLD_EXPIRED);
    }
    return state.status() == HoldStatus.ACTIVE
        ? Optional.empty()
        : Optional.of(Code.HOLD_NOT_ACTIVE);
  }

  // The row lock waits for nothing, because everything that finishes a hold locks its payer first.
  // It is a safety net for future code that forgets to.
  private HoldState lockState(UUID holdId) {
    return jdbc.sql(
            """
            SELECT status, expires_at <= clock_timestamp() AS overdue
              FROM holds
             WHERE id = :hold
               FOR UPDATE
            """)
        .param("hold", holdId)
        .query((row, n) ->
            new HoldState(HoldStatus.valueOf(row.getString("status")), row.getBoolean("overdue")))
        .single();
  }

  /**
   * Empty unless the caller owns the payee account, so the payer and strangers get the same answer
   * as for a hold that does not exist.
   */
  private Optional<Hold> findForPayee(UUID holdId, UUID callerId) {
    return find(holdId).filter(hold -> callerId.equals(hold.payeeOwnerId()));
  }

  private Optional<Hold> find(UUID holdId) {
    return jdbc.sql(
            """
            SELECT h.id, h.payer_account_id, h.payee_account_id, payee.owner_id,
                   h.amount_minor, h.currency, h.expires_at
              FROM holds h
              JOIN accounts payee ON payee.id = h.payee_account_id
             WHERE h.id = :hold
            """)
        .param("hold", holdId)
        .query((row, n) ->
            new Hold(
                row.getObject("id", UUID.class),
                row.getObject("payer_account_id", UUID.class),
                row.getObject("payee_account_id", UUID.class),
                row.getObject("owner_id", UUID.class),
                new Money(row.getLong("amount_minor"), row.getString("currency")),
                row.getObject("expires_at", OffsetDateTime.class).toInstant()))
        .optional();
  }
}
