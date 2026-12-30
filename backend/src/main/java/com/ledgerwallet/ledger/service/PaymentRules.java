package com.ledgerwallet.ledger.service;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.Ledger.LockedAccount;
import com.ledgerwallet.ledger.service.MoneyResult.Code;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Who may pay whom: the same for a transfer and for a hold, which is a payment made later. */
final class PaymentRules {

  private PaymentRules() {}

  /** Why the payment is refused, before looking at funds. {@code accounts} are the locked ones. */
  static Optional<Code> refusal(
      UUID callerId, UUID fromId, UUID toId, Money amount, Map<UUID, LockedAccount> accounts) {
    LockedAccount from = accounts.get(fromId);
    LockedAccount to = accounts.get(toId);
    if (!amount.isPositive()) {
      return Optional.of(Code.INVALID_AMOUNT);
    }
    if (fromId.equals(toId)) {
      return Optional.of(Code.SAME_ACCOUNT);
    }
    // Someone else's account is reported as missing, so a caller cannot probe for accounts.
    if (from == null || !callerId.equals(from.ownerId())) {
      return Optional.of(Code.ACCOUNT_NOT_FOUND);
    }
    // System accounts have no owner and cannot be paid into.
    if (to == null || to.ownerId() == null) {
      return Optional.of(Code.ACCOUNT_NOT_FOUND);
    }
    if (!from.balance().currency().equals(amount.currency())
        || !to.balance().currency().equals(amount.currency())) {
      return Optional.of(Code.CURRENCY_MISMATCH);
    }
    return Optional.empty();
  }
}
