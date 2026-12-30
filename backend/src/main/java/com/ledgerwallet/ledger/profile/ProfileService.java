package com.ledgerwallet.ledger.profile;

import com.ledgerwallet.ledger.profile.SignInResult.Ready;
import com.ledgerwallet.ledger.profile.SignInResult.Refused;
import com.ledgerwallet.ledger.security.Caller;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Creates a user's profile and wallet at their first sign-in, and finds recipients by username. */
@Service
public class ProfileService {

  private static final String WALLET_CURRENCY = "USD";

  // The same rules as the profiles table, checked here first to give a clear error.
  private static final Pattern USERNAME = Pattern.compile("[a-z0-9_]{3,30}");
  private static final int MAX_DISPLAY_NAME = 80;

  private final JdbcClient jdbc;
  private final TransactionTemplate transaction;

  ProfileService(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * Returns the caller's profile, creating it and an empty wallet the first time.
   *
   * <p>The stored names are kept even if the token's change later. The display name is what senders
   * check before they pay, so a wallet that people already know must not quietly take a new one.
   */
  public SignInResult signIn(Caller caller) {
    Optional<Profile> existing = find(caller.id());
    if (existing.isPresent()) {
      return new Ready(existing.get());
    }
    if (!isAllowed(caller)) {
      return Refused.PROFILE_NOT_ALLOWED;
    }
    try {
      transaction.executeWithoutResult(status -> create(caller));
    } catch (DuplicateKeyException usernameExists) {
      // Usually another user's. Two first requests from the same user can also end here, because
      // ON CONFLICT covers only the subject. Looking again tells the two apart.
    }
    return find(caller.id()).<SignInResult>map(Ready::new).orElse(Refused.USERNAME_TAKEN);
  }

  /** Empty for an unknown username, including a user who has never signed in. */
  public Optional<Recipient> findRecipient(String username) {
    return jdbc.sql("SELECT username, display_name FROM profiles WHERE username = :username")
        .param("username", username.toLowerCase(Locale.ROOT))
        .query((row, n) -> new Recipient(row.getString("username"), row.getString("display_name")))
        .optional();
  }

  private static boolean isAllowed(Caller caller) {
    String name = caller.displayName();
    // PostgreSQL counts characters, where length() would count an emoji as two.
    return USERNAME.matcher(caller.username()).matches()
        && !name.isBlank()
        && name.codePointCount(0, name.length()) <= MAX_DISPLAY_NAME;
  }

  // Profile first: a simultaneous first request waits here, then inserts nothing. Accounts cannot
  // be deleted, so a request that lost must not have created one.
  private void create(Caller caller) {
    UUID accountId = UUID.randomUUID();
    int inserted =
        jdbc.sql(
                """
                INSERT INTO profiles (subject, username, display_name, wallet_account_id)
                VALUES (:subject, :username, :name, :account)
                ON CONFLICT (subject) DO NOTHING
                """)
            .param("subject", caller.id())
            .param("username", caller.username())
            .param("name", caller.displayName())
            .param("account", accountId)
            .update();
    if (inserted == 0) {
      return;
    }
    jdbc.sql(
            "INSERT INTO accounts (id, owner_id, kind, currency)"
                + " VALUES (:account, :owner, 'CUSTOMER', :currency)")
        .param("account", accountId)
        .param("owner", caller.id())
        .param("currency", WALLET_CURRENCY)
        .update();
    jdbc.sql("INSERT INTO account_balances (account_id, currency) VALUES (:account, :currency)")
        .param("account", accountId)
        .param("currency", WALLET_CURRENCY)
        .update();
  }

  private Optional<Profile> find(UUID subject) {
    return jdbc.sql(
            """
            SELECT p.username, p.display_name, a.id, a.currency
              FROM profiles p
              JOIN accounts a ON a.id = p.wallet_account_id
             WHERE p.subject = :subject
            """)
        .param("subject", subject)
        .query((row, n) ->
            new Profile(
                row.getString("username"),
                row.getString("display_name"),
                row.getObject("id", UUID.class),
                row.getString("currency")))
        .optional();
  }
}
