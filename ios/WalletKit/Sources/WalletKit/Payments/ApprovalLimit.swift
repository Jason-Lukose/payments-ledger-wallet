import Foundation
import Observation

/// The amount above which sending asks for Face ID or the passcode. It belongs to the phone and not
/// to a user, because so does the passcode.
@MainActor @Observable
public final class ApprovalLimit {

  public enum NotChanged: Error, Equatable {
    case notApproved
    case noPasscode
  }

  public static let standard = Money(minorUnits: 50_00, currency: "USD")
  private static let name = "approvalLimit"

  public private(set) var amount: Money

  private let defaults: UserDefaults
  private let approver: any Approver

  public init(defaults: UserDefaults = .standard, approver: any Approver = DeviceOwnerApprover()) {
    self.defaults = defaults
    self.approver = approver
    amount =
      defaults.data(forKey: Self.name)
      .flatMap { try? JSONDecoder().decode(Money.self, from: $0) } ?? Self.standard
  }

  /// Amounts in another currency can't be compared, so they always need approval.
  public func needsApproval(_ payment: Money) -> Bool {
    payment.currency != amount.currency || payment.minorUnits > amount.minorUnits
  }

  /// Raising the limit needs approval. Otherwise someone else could raise it and then send.
  public func change(to new: Money) async throws(NotChanged) {
    if needsApproval(new) {
      switch await approver.approve(
        reason: "Send up to \(new.formatted()) without Face ID or passcode")
      {
      case .approved: break
      case .notApproved: throw .notApproved
      case .noPasscode: throw .noPasscode
      }
    }
    amount = new
    defaults.set(try? JSONEncoder().encode(new), forKey: Self.name)
  }
}
