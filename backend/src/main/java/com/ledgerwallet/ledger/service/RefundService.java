package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Lets the recipient of a transfer send it back, in one or more parts that together never exceed
 * it. The sender's fee is not returned. Only transfers can be refunded, not captured holds.
 */
@Service
public class RefundService {

  private record Transfer(UUID entryId, UUID senderId, UUID recipientId, Money amount) {}

  private final JdbcClient jdbc;
  private final Ledger ledger;
  private final IdempotentExecutor executor;

  RefundService(JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.executor = executor;
  }

  public MoneyResult refund(RefundCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "REFUND",
        List.of(
            command.callerId().toString(),
            command.transferId().toString(),
            Long.toString(command.amount().minorUnits()),
            command.amount().currency()),
        () -> refundLocked(command));
  }

  private MoneyResult refundLocked(RefundCommand command) {
    Money amount = command.amount();
    // Reading before locking is safe: a transfer and an account's owner never change.
    Optional<Transfer> found = findForRecipient(command.transferId(), command.callerId());
    if (found.isEmpty()) {
      return new Rejected(Code.TRANSFER_NOT_FOUND);
    }
    Transfer transfer = found.get();
    if (!amount.isPositive()) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (!amount.currency().equals(transfer.amount().currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }

    LockedAccount recipient =
        ledger
            .lock(List.of(transfer.senderId(), transfer.recipientId()))
            .get(transfer.recipientId());
    // Both checks must come after the lock. A simultaneous reversal or refund of this transfer
    // needs
    // the same locks, so it has committed by now, and these new statements see it.
    if (ledger.isReversed(transfer.entryId())) {
      return new Rejected(Code.ALREADY_REVERSED);
    }
    long refundable = transfer.amount().minorUnits() - refundedMinor(command.transferId());
    if (amount.minorUnits() > refundable) {
      return new Rejected(Code.REFUND_EXCEEDS_TRANSFER);
    }
    if (recipient.available().minorUnits() < amount.minorUnits()) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }

    UUID entryId =
        ledger.post(
            JournalEntry.move(
                EntryType.REFUND, transfer.recipientId(), transfer.senderId(), amount));
    jdbc.sql(
            """
            INSERT INTO refunds (transfer_id, entry_id, amount_minor, currency)
            VALUES (:transfer, :entry, :amount, :currency)
            """)
        .param("transfer", command.transferId())
        .param("entry", entryId)
        .param("amount", amount.minorUnits())
        .param("currency", amount.currency())
        .update();
    return new Completed(
        entryId, command.transferId(), transfer.recipientId(), transfer.senderId(), amount);
  }

  /** Empty for the sender and strangers too, so they cannot tell that the transfer exists. */
  private Optional<Transfer> findForRecipient(UUID transferId, UUID callerId) {
    return jdbc.sql(
            """
            SELECT t.entry_id, t.from_account_id, t.to_account_id, t.amount_minor, t.currency
              FROM transfers t
              JOIN accounts recipient ON recipient.id = t.to_account_id
             WHERE t.id = :transfer AND recipient.owner_id = :caller
            """)
        .param("transfer", transferId)
        .param("caller", callerId)
        .query((row, n) ->
            new Transfer(
                row.getObject("entry_id", UUID.class),
                row.getObject("from_account_id", UUID.class),
                row.getObject("to_account_id", UUID.class),
                new Money(row.getLong("amount_minor"), row.getString("currency"))))
        .optional();
  }

  private long refundedMinor(UUID transferId) {
    return jdbc.sql(
            "SELECT coalesce(sum(amount_minor), 0) FROM refunds WHERE transfer_id = :transfer")
        .param("transfer", transferId)
        .query(Long.class)
        .single();
  }
}
