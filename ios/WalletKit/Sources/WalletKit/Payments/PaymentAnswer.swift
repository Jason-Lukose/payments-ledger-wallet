/// What one attempt says about its payment.
enum PaymentAnswer: Equatable {
  /// Final, whatever happened to earlier attempts.
  case final(PaymentOutcome)
  /// This attempt was refused before the server looked at the key, and the refusal wasn't stored.
  /// An earlier attempt may still be running, and may still succeed.
  case refusedThisTime(ErrorCode)
  /// This attempt was certainly not carried out. Says nothing about earlier ones.
  case notCarriedOut(retryAfter: Duration?)
  /// Anything may have happened, and may still be happening.
  case unknown

  init(_ error: any Error) {
    switch error {
    case APIError.problem(let problem): self.init(problem)
    case APIError.signInNeeded: self = .notCarriedOut(retryAfter: nil)
    // No answer, or one that can't be read. Even an unreadable 200 isn't a success: it may come from
    // a hotel's Wi-Fi page.
    default: self = .unknown
    }
  }

  // No default branch, on purpose: someone has to decide what a new code means.
  private init(_ problem: Problem) {
    switch problem.code {
    // Stored under the key, in the same transaction that decided it. Every later attempt gets the
    // same answer, so an earlier one can't have moved money.
    case .insufficientFunds, .currencyMismatch, .sameAccount:
      self = .final(.refused(problem.code))
    case .idempotencyKeyReused:
      self = .final(.unclear)
    case .recipientNotFound, .validationFailed, .malformedRequest, .missingHeader,
      .payloadTooLarge, .unsupportedMediaType, .profileRequired, .profileNotAllowed, .notFound,
      .accountNotFound:
      self = .refusedThisTime(problem.code)
    case .tooManyRequests, .unauthenticated:
      self = .notCarriedOut(retryAfter: problem.retryAfter)
    case .requestInProgress, .internalError, .serviceUnavailable, .signInUnavailable,
      .usernameTaken, .unknown:
      self = .unknown
    }
  }
}
