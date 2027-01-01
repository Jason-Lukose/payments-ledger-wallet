import Observation

/// Adding test money: the amount that is typed, and what happens when it is confirmed. One for each
/// time the sheet is opened.
@MainActor @Observable
public final class AddMoney {

  public enum Problem: Equatable, Sendable {
    case amount(AmountInput.Problem)
    case aboveMaximum
    case notStarted(PaymentNotStarted)
  }

  public var text = "" {
    didSet { if text != oldValue { problem = nil } }
  }
  public private(set) var problem: Problem?
  public private(set) var isConfirming = false

  /// The most that the server accepts at once. `ContractTests` compares it with `openapi.json`.
  public let maximum: Money
  static let maximumMinorUnits: Int64 = 1_000_000_00

  private let payments: Payments
  private var draft: PaymentDraft?

  public init(payments: Payments, currency: String) {
    self.payments = payments
    maximum = Money(minorUnits: Self.maximumMinorUnits, currency: currency)
  }

  /// True once the payment is saved. Its result appears in `Payments.current`.
  public func confirm() async -> Bool {
    guard !isConfirming, let draft = currentDraft() else { return false }
    isConfirming = true
    defer { isConfirming = false }
    do {
      try await payments.confirm(draft)
    } catch {
      // A second tap: the first one has already paid.
      if error == .alreadyConfirmed { return true }
      problem = .notStarted(error)
      return false
    }
    return true
  }

  /// The same draft for as long as the amount is the same, so a second tap has the same key and can't
  /// pay twice. Nil if the text isn't an amount that can be added.
  private func currentDraft() -> PaymentDraft? {
    let amount: Money
    do {
      amount = try AmountInput.parse(text, currency: maximum.currency)
    } catch {
      problem = .amount(error)
      return nil
    }
    guard amount.minorUnits <= maximum.minorUnits else {
      problem = .aboveMaximum
      return nil
    }
    if draft?.amount != amount {
      draft = PaymentDraft(.deposit, amount: amount)
    }
    return draft
  }
}
