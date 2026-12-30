package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.EntryType;
import com.ledgerwallet.ledger.domain.JournalEntry;
import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.Fee;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Deposits and transfers. Each runs once per idempotency key (see {@link IdempotentExecutor}),
 * locks the balances, decides under those locks whether to refuse, and only then writes.
 *
 * <p>A transfer may cost its sender a fee. It is posted as an entry of its own, so the transfer's
 * entry always shows exactly what the recipient got, but in the same transaction.
 */
@Service
@EnableConfigurationProperties(PaymentProperties.class)
public class TransferService {

  private final JdbcClient jdbc;
  private final Ledger ledger;
  private final IdempotentExecutor executor;
  private final long feeMinor;

  TransferService(
      JdbcClient jdbc, Ledger ledger, IdempotentExecutor executor, PaymentProperties payments) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.executor = executor;
    this.feeMinor = payments.transferFee();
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
    UUID funding = systemAccount("TEST_FUNDING", amount.currency());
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
    boolean charged = feeMinor > 0;
    UUID feeIncome = charged ? systemAccount("FEE_INCOME", amount.currency()) : null;
    List<UUID> ids = new ArrayList<>(List.of(command.fromAccountId(), command.toAccountId()));
    // Only when there is a fee: every transfer that locks this account waits for the one before.
    if (feeIncome != null) {
      ids.add(feeIncome);
    }
    Map<UUID, LockedAccount> accounts = ledger.lock(ids);

    Optional<Code> refusal =
        PaymentRules.refusal(
            command.callerId(), command.fromAccountId(), command.toAccountId(), amount, accounts);
    if (refusal.isPresent()) {
      return new Rejected(refusal.get());
    }
    LockedAccount from = accounts.get(command.fromAccountId());
    LockedAccount to = accounts.get(command.toAccountId());
    if (charged && feeIncome == null) {
      return new Rejected(Code.UNSUPPORTED_CURRENCY);
    }
    // Subtracting cannot overflow here, while amount + fee could.
    if (from.available().minus(amount).minorUnits() < feeMinor) {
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
    Fee fee = charged ? chargeFee(transferId, from.id(), feeIncome, amount.currency()) : null;
    return new Completed(entryId, transferId, from.id(), to.id(), amount, fee);
  }

  private Fee chargeFee(UUID transferId, UUID sender, UUID feeIncome, String currency) {
    Money amount = new Money(feeMinor, currency);
    UUID entryId = ledger.post(JournalEntry.move(EntryType.FEE, sender, feeIncome, amount));
    jdbc.sql(
            """
            INSERT INTO transfer_fees (transfer_id, entry_id, currency)
            VALUES (:transfer, :entry, :currency)
            """)
        .param("transfer", transferId)
        .param("entry", entryId)
        .param("currency", currency)
        .update();
    return new Fee(entryId, amount);
  }

  /** Null if there is none in this currency. Safe to read before locking: accounts never change. */
  private UUID systemAccount(String code, String currency) {
    return jdbc.sql("SELECT id FROM accounts WHERE code = :code AND currency = :currency")
        .param("code", code)
        .param("currency", currency)
        .query(UUID.class)
        .optional()
        .orElse(null);
  }
}
