import Observation

/// Changing the approval limit: the amount that is typed, and why it wasn't accepted.
@MainActor @Observable
public final class LimitChange {

  public enum Problem: Equatable, Sendable {
    case amount(AmountInput.Problem)
    case notChanged(ApprovalLimit.NotChanged)
  }

  public var text = "" {
    didSet { if text != oldValue { problem = nil } }
  }
  public private(set) var problem: Problem?
  /// Also while Face ID or the passcode is asked for.
  public private(set) var isSaving = false

  private let limit: ApprovalLimit
  private let currency: String

  /// `currency` is that of the wallet: a limit in another one can't be compared with its payments.
  public init(limit: ApprovalLimit, currency: String) {
    self.limit = limit
    self.currency = currency
  }

  /// True if the limit is now the typed amount.
  public func save() async -> Bool {
    guard !isSaving else { return false }
    isSaving = true
    defer { isSaving = false }
    let amount: Money
    do {
      amount = try AmountInput.parse(text, currency: currency)
    } catch {
      problem = .amount(error)
      return false
    }
    do {
      try await limit.change(to: amount)
    } catch {
      problem = .notChanged(error)
      return false
    }
    return true
  }
}
