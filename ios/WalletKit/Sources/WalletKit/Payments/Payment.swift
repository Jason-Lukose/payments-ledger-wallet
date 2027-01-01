import Foundation

/// What a person is about to confirm. A screen makes one when it shows the review step.
///
/// Nothing in it can change, so the amount that is approved is the amount that is saved and sent.
/// Its id becomes the idempotency key, so two taps on one review can never be two payments, even if
/// the first tap's payment is already finished when the second one is handled.
public struct PaymentDraft: Hashable, Identifiable, Sendable {
  public let id: UUID
  public let kind: PaymentKind
  public let amount: Money

  public init(_ kind: PaymentKind, amount: Money) {
    id = UUID()
    self.kind = kind
    self.amount = amount
  }
}

public enum PaymentKind: Hashable, Sendable {
  case transfer(to: Person)
  /// Adds test money to the person's own wallet.
  case deposit
}

/// A payment that was confirmed and saved.
public struct Payment: Hashable, Identifiable, Sendable {
  public enum State: Hashable, Sendable {
    /// The first request is on its way.
    case sending
    /// The payment may or may not have happened. The app keeps asking.
    case checking
    case finished(PaymentOutcome)
  }

  /// The idempotency key.
  public let id: UUID
  /// The wallet it is paid from. It is only ever sent as this wallet's owner.
  public let owner: UUID
  public let kind: PaymentKind
  public let amount: Money
  public let createdAt: Date
  public internal(set) var state: State

  public var isFinished: Bool {
    if case .finished = state { true } else { false }
  }
}

/// How a payment ended, according to the server.
public enum PaymentOutcome: Hashable, Codable, Sendable {
  case done(PaymentReceipt)
  /// No money moved, and none will.
  case refused(ErrorCode)
  /// The server says that the key belongs to a different payment. That should be impossible, so the
  /// app can't tell what happened. The person should look at their activity.
  case unclear
}

public enum PaymentReceipt: Hashable, Codable, Sendable {
  case transfer(TransferReceipt)
  case deposit(DepositReceipt)
}

extension ErrorCode: Codable {}
