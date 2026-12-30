package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.security.Caller;
import com.ledgerwallet.ledger.web.ErrorCode;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Finds people's wallets. All of this is read before the money transaction starts, which is safe
 * because a username, its wallet and an account's owner never change once they exist.
 */
@Component
class Wallets {

  record Payee(UUID accountId, Person person) {}

  private final JdbcClient jdbc;

  Wallets(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Runs {@code action} with the caller's own wallet. Requests never name the account to pay from,
   * so they cannot name someone else's.
   */
  ResponseEntity<?> withOwn(Caller caller, Function<UUID, ResponseEntity<?>> action) {
    Optional<UUID> wallet =
        jdbc.sql("SELECT wallet_account_id FROM profiles WHERE subject = :caller")
            .param("caller", caller.id())
            .query(UUID.class)
            .optional();
    return wallet.isPresent()
        ? action.apply(wallet.get())
        : ErrorCode.PROFILE_REQUIRED.problem().response();
  }

  Optional<Payee> findPayee(String username) {
    return jdbc.sql(
            """
            SELECT username, display_name, wallet_account_id
              FROM profiles
             WHERE username = :username
            """)
        .param("username", username)
        .query(
            (row, n) -> new Payee(row.getObject("wallet_account_id", UUID.class), Person.from(row)))
        .optional();
  }

  @Nullable Person ownerOf(UUID accountId) {
    return jdbc.sql(
            """
            SELECT p.username, p.display_name
              FROM accounts a
              JOIN profiles p ON p.subject = a.owner_id
             WHERE a.id = :account
            """)
        .param("account", accountId)
        .query((row, n) -> Person.from(row))
        .optional()
        .orElse(null);
  }
}
