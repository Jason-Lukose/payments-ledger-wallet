/// Why the person can't make a new payment now. Screens say so before anything is typed; `Payments`
/// checks again when a payment is confirmed.
public enum PaymentObstacle: Sendable {
  case unfinishedPayment
  case offline
}

extension Wallet {

  /// Nil if a payment can be made.
  public var obstacle: PaymentObstacle? {
    if hasUnfinishedPayment { return .unfinishedPayment }
    // The last request got no answer, so a payment probably wouldn't get one either.
    if account.problem == .noAnswer { return .offline }
    return nil
  }

  public var hasUnfinishedPayment: Bool {
    payments.current.map { !$0.isFinished } ?? false
  }
}
