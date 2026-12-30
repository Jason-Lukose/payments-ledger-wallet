package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Deposits and transfers. Each runs once per idempotency key (see {@link IdempotentExecutor}),
 * locks the balances, decides under those locks whether to refuse, and only then writes.
 */
@Service
public class TransferService {

  private final JdbcClient jdbc;
  private final Ledger ledger;
  private final IdempotentExecutor executor;

  TransferService(JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.executor = executor;
  }

  public MoneyResult deposit(DepositCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "DEPOSIT",
        List.of(
            command.callerId().toString(),
            command.accountId().toString(),
            Long.toString(command.amount().minorUnits()),
            command.amount().currency()),
        () -> depositLocked(command));
  }

  public MoneyResult transfer(TransferCommand command) {
    return executor.execute(
        command.callerId(),
        command.idempotencyKey(),
        "TRANSFER",
        List.of(
            command.callerId().toString(),
            command.fromAccountId().toString(),
            command.toAccountId().toString(),
            Long.toString(command.amount().minorUnits()),
            command.amount().currency()),
        () -> transferLocked(command));
  }

  private MoneyResult depositLocked(DepositCommand command) {
    Money amount = command.amount();
    UUID funding =
        jdbc.sql("SELECT id FROM accounts WHERE code = 'TEST_FUNDING' AND currency = :currency")
            .param("currency", amount.currency())
            .query(UUID.class)
            .optional()
            .orElse(null);
    List<UUID> ids = new ArrayList<>(List.of(command.accountId()));
    if (funding != null) {
      ids.add(funding);
    }
    Map<UUID, LockedAccount> accounts = ledger.lock(ids);
    LockedAccount account = accounts.get(command.accountId());

    if (!amount.isPositive()) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (account == null || !command.callerId().equals(account.ownerId())) {
      return new Rejected(Code.ACCOUNT_NOT_FOUND);
    }
    if (!account.balance().currency().equals(amount.currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    if (funding == null) {
      return new Rejected(Code.UNSUPPORTED_CURRENCY);
    }

    UUID entryId = ledger.post(JournalEntry.move(EntryType.DEPOSIT, funding, account.id(), amount));
    return new Completed(entryId, null, funding, account.id(), amount);
  }

  private MoneyResult transferLocked(TransferCommand command) {
    Money amount = command.amount();
    Map<UUID, LockedAccount> accounts =
        ledger.lock(List.of(command.fromAccountId(), command.toAccountId()));
    LockedAccount from = accounts.get(command.fromAccountId());
    LockedAccount to = accounts.get(command.toAccountId());

    if (!amount.isPositive()) {
      return new Rejected(Code.INVALID_AMOUNT);
    }
    if (command.fromAccountId().equals(command.toAccountId())) {
      return new Rejected(Code.SAME_ACCOUNT);
    }
    // Someone else's account is reported as missing, so a caller cannot probe for accounts.
    if (from == null || !command.callerId().equals(from.ownerId())) {
      return new Rejected(Code.ACCOUNT_NOT_FOUND);
    }
    // System accounts have no owner and cannot be paid into.
    if (to == null || to.ownerId() == null) {
      return new Rejected(Code.ACCOUNT_NOT_FOUND);
    }
    if (!from.balance().currency().equals(amount.currency())
        || !to.balance().currency().equals(amount.currency())) {
      return new Rejected(Code.CURRENCY_MISMATCH);
    }
    if (from.balance().minorUnits() < amount.minorUnits()) {
      return new Rejected(Code.INSUFFICIENT_FUNDS);
    }

    UUID entryId = ledger.post(JournalEntry.move(EntryType.TRANSFER, from.id(), to.id(), amount));
    UUID transferId =
        jdbc.sql(
                """
                INSERT INTO transfers
                  (from_account_id, to_account_id, amount_minor, currency, status, entry_id)
                VALUES (:from, :to, :amount, :currency, 'COMPLETED', :entry)
                RETURNING id
                """)
            .param("from", from.id())
            .param("to", to.id())
            .param("amount", amount.minorUnits())
            .param("currency", amount.currency())
            .param("entry", entryId)
            .query(UUID.class)
            .single();
    return new Completed(entryId, transferId, from.id(), to.id(), amount);
  }
}
