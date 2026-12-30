import LocalAuthentication

public enum ApprovalResult: Sendable {
  case approved
  /// Cancelled, or not recognised.
  case notApproved
  /// The phone has no passcode, so there is nothing to check.
  case noPasscode
}

/// Asks whoever holds the phone to prove that it is theirs. This only protects a phone that was left
/// unlocked. It is no security boundary: the server decides what a signed-in user may do.
public protocol Approver: Sendable {
  func approve(reason: String) async -> ApprovalResult
}

/// Face ID, Touch ID or the passcode.
public struct DeviceOwnerApprover: Approver {
  public init() {}

  public func approve(reason: String) async -> ApprovalResult {
    do {
      // A new context each time. A used one can say yes again without asking.
      let approved = try await LAContext().evaluatePolicy(
        .deviceOwnerAuthentication, localizedReason: reason)
      return approved ? .approved : .notApproved
    } catch {
      return Self.result(of: error)
    }
  }

  static func result(of error: any Error) -> ApprovalResult {
    (error as? LAError)?.code == .passcodeNotSet ? .noPasscode : .notApproved
  }
}
