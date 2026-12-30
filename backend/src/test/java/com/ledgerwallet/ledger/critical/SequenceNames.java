package com.ledgerwallet.ledger.critical;

import com.ledgerwallet.ledger.domain.Money;
import com.ledgerwallet.ledger.service.CaptureHoldCommand;
import com.ledgerwallet.ledger.service.CreateHoldCommand;
import com.ledgerwallet.ledger.service.DepositCommand;
import com.ledgerwallet.ledger.service.MoneyResult.Completed;
import com.ledgerwallet.ledger.service.MoneyResult.HoldChanged;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.service.RefundCommand;
import com.ledgerwallet.ledger.service.ReleaseHoldCommand;
import com.ledgerwallet.ledger.service.ReversalCommand;
import com.ledgerwallet.ledger.service.TransferCommand;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Turns commands and results into readable lines. Ids differ on every run, so entries, transfers
 * and holds are numbered in the order they appeared in the sequence.
 */
final class SequenceNames {

  private final LedgerModel model;
  private final Map<UUID, String> names = new HashMap<>();

  SequenceNames(LedgerModel model) {
    this.model = model;
  }

  void put(UUID id, String name) {
    names.put(id, name);
  }

  /** The name of a person or account. */
  String of(UUID id) {
    return names.getOrDefault(id, "unknown");
  }

  String entry(UUID id) {
    return numbered("entry", id, model.entries(), LedgerModel.Entry::id);
  }

  String transfer(UUID id) {
    return numbered("transfer", id, model.transfers(), t -> t.id);
  }

  String hold(UUID id) {
    return numbered("hold", id, model.holds(), h -> h.id);
  }

  private static <T> String numbered(String kind, UUID id, List<T> known, Function<T, UUID> idOf) {
    for (int i = 0; i < known.size(); i++) {
      if (id != null && id.equals(idOf.apply(known.get(i)))) {
        return kind + "#" + i;
      }
    }
    return "unknown-" + kind;
  }

  String describe(Object value) {
    return switch (value) {
      case DepositCommand c ->
          line(c.callerId(), c.idempotencyKey(), "deposit", describe(c.amount()))
              + " into "
              + of(c.accountId());
      case TransferCommand c ->
          line(c.callerId(), c.idempotencyKey(), "transfer", describe(c.amount()))
              + between(c.fromAccountId(), c.toAccountId());
      case ReversalCommand c ->
          line(c.callerId(), c.idempotencyKey(), "reverse", entry(c.entryId()));
      case CreateHoldCommand c ->
          line(c.callerId(), c.idempotencyKey(), "hold", describe(c.amount()))
              + between(c.payerAccountId(), c.payeeAccountId());
      case CaptureHoldCommand c ->
          line(c.callerId(), c.idempotencyKey(), "capture", describe(c.amount()))
              + " of "
              + hold(c.holdId());
      case ReleaseHoldCommand c ->
          line(c.callerId(), c.idempotencyKey(), "release", hold(c.holdId()));
      case RefundCommand c ->
          line(c.callerId(), c.idempotencyKey(), "refund", describe(c.amount()))
              + " of "
              + transfer(c.transferId());
      case Money money -> money.minorUnits() + " " + money.currency();
      case Completed done ->
          "completed %s: %s%s%s"
              .formatted(
                  entry(done.entryId()),
                  describe(done.amount()),
                  between(done.fromAccountId(), done.toAccountId()),
                  done.fee() == null ? "" : ", fee " + describe(done.fee().amount()));
      case HoldChanged hold ->
          "%s %s: %s%s"
              .formatted(
                  hold.status(),
                  hold(hold.holdId()),
                  describe(hold.amount()),
                  between(hold.payerAccountId(), hold.payeeAccountId()));
      case Rejected rejected -> rejected.code().name();
      default -> value.toString();
    };
  }

  private String line(UUID caller, String key, String verb, String what) {
    return "%s %s %s %s".formatted(of(caller), key, verb, what);
  }

  private String between(UUID from, UUID to) {
    return " from " + of(from) + " to " + of(to);
  }
}
