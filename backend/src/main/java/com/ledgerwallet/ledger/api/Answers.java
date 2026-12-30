package com.ledgerwallet.ledger.api;

import com.ledgerwallet.ledger.service.MoneyResult;
import com.ledgerwallet.ledger.service.MoneyResult.Rejected;
import com.ledgerwallet.ledger.web.ErrorCode;
import com.ledgerwallet.ledger.web.MoneyErrors;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.http.ResponseEntity;

/** Turns results into responses. */
final class Answers {

  private Answers() {}

  /**
   * A replay must get the same bytes as the first response. So {@code body} may use only the
   * result, which is stored under the key, and things that never change, such as names.
   *
   * <p>The status is 200 and not 201, because a replay creates nothing.
   */
  static <T extends MoneyResult> ResponseEntity<?> to(
      MoneyResult result, Class<T> success, Function<T, ?> body) {
    return result instanceof Rejected rejected
        ? MoneyErrors.problem(rejected.code()).response()
        : ResponseEntity.ok(body.apply(success.cast(result)));
  }

  /** Something that belongs to someone else must look the same as something that does not exist. */
  static ResponseEntity<?> foundOrNot(Optional<?> found) {
    return found.isPresent()
        ? ResponseEntity.ok(found.get())
        : ErrorCode.NOT_FOUND.problem().response();
  }
}
