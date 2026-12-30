package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Opening customer accounts and reading their balances. */
@Service
public class AccountService {

  private final JdbcClient jdbc;
  private final TransactionTemplate transaction;

  AccountService(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** Creates a customer account with a zero balance and returns its id. */
  public UUID openAccount(UUID ownerId, String currency) {
    if (ownerId == null) {
      throw new IllegalArgumentException("an account needs an owner");
    }
    new Money(0, currency); // rejects a malformed currency code
    return transaction.execute(status -> {
      UUID accountId =
          jdbc.sql(
                  "INSERT INTO accounts (owner_id, kind, currency)"
                      + " VALUES (:owner, 'CUSTOMER', :currency) RETURNING id")
              .param("owner", ownerId)
              .param("currency", currency)
              .query(UUID.class)
              .single();
      jdbc.sql(
              "INSERT INTO account_balances (account_id, currency)"
                  + " VALUES (:account, :currency)")
          .param("account", accountId)
          .param("currency", currency)
          .update();
      return accountId;
    });
  }

  /** Empty when there is no such account or it is not the caller's: the two look the same. */
  public Optional<Money> balance(UUID callerId, UUID accountId) {
    return jdbc.sql(
            """
            SELECT b.balance_minor, b.currency
              FROM account_balances b
              JOIN accounts a ON a.id = b.account_id
             WHERE a.id = :account AND a.owner_id = :caller
            """)
        .param("account", accountId)
        .param("caller", callerId)
        .query((row, n) -> new Money(row.getLong("balance_minor"), row.getString("currency")))
        .optional();
  }
}
