import Foundation

// The parts of the API's answers that the app reads. `ContractTests` compares them with
// `backend/openapi.json`.

public struct Profile: Codable, Hashable, Sendable {
  public let accountId: UUID
  public let currency: String
  public let username: String
  public let displayName: String
}

public struct Person: Codable, Hashable, Sendable {
  public let username: String
  public let displayName: String

  public init(username: String, displayName: String) {
    self.username = username
    self.displayName = displayName
  }
}

public struct Balance: Codable, Hashable, Sendable {
  public let accountId: UUID
  public let currency: String
  public let availableMinor: Int64
  public let pendingMinor: Int64

  /// What can be spent.
  public var available: Money { Money(minorUnits: availableMinor, currency: currency) }
  /// Reserved for someone, but not paid yet.
  public var pending: Money { Money(minorUnits: pendingMinor, currency: currency) }
}

public struct ActivityPage: Codable, Hashable, Sendable {
  public let items: [ActivityItem]
  /// Nil on the last page.
  public let nextCursor: String?
}

public struct ActivityItem: Codable, Hashable, Sendable, Identifiable {
  public let entryId: UUID
  public let type: ActivityType
  /// Negative when money left the account.
  public let amountMinor: Int64
  public let currency: String
  public let createdAt: Date
  public let counterparty: Person?
  public let transferId: UUID?
  public let holdId: UUID?

  public var id: UUID { entryId }
  public var amount: Money { Money(minorUnits: amountMinor, currency: currency) }
}

public enum ActivityType: String, Codable, CaseIterable, Sendable {
  case deposit = "DEPOSIT"
  case transfer = "TRANSFER"
  case reversal = "REVERSAL"
  case capture = "CAPTURE"
  case refund = "REFUND"
  case fee = "FEE"
  /// Added to the API after this version of the app.
  case other = ""

  public init(from decoder: any Decoder) throws {
    self = Self(rawValue: try decoder.singleValueContainer().decode(String.self)) ?? .other
  }
}

public struct TransferDetails: Codable, Hashable, Sendable {
  public enum Direction: String, Codable, Sendable {
    case sent = "SENT"
    case received = "RECEIVED"
  }

  public let transferId: UUID
  public let direction: Direction
  public let amountMinor: Int64
  public let currency: String
  public let counterparty: Person?
  public let createdAt: Date
  /// Only for the sender.
  public let feeMinor: Int64?
  public let refundedMinor: Int64
  public let reversed: Bool
  /// Oldest first, starting with `sent`.
  public let history: [HistoryEvent]

  public var amount: Money { Money(minorUnits: amountMinor, currency: currency) }
  public var refunded: Money { Money(minorUnits: refundedMinor, currency: currency) }
}

public struct HoldDetails: Codable, Hashable, Sendable {
  public enum Role: String, Codable, Sendable {
    case payer = "PAYER"
    case payee = "PAYEE"
  }

  public let holdId: UUID
  public let role: Role
  public let amountMinor: Int64
  public let capturedMinor: Int64?
  public let currency: String
  public let counterparty: Person?
  public let createdAt: Date
  public let expiresAt: Date
  /// Oldest first, starting with `created`.
  public let history: [HistoryEvent]

  public var amount: Money { Money(minorUnits: amountMinor, currency: currency) }
}

/// Something that happened to a transfer or a hold. Its currency is that of the whole.
public struct HistoryEvent: Codable, Hashable, Sendable {
  public enum Kind: String, Codable, CaseIterable, Sendable {
    case sent = "SENT"
    case refunded = "REFUNDED"
    case reversed = "REVERSED"
    case created = "CREATED"
    case captured = "CAPTURED"
    case released = "RELEASED"
    case expired = "EXPIRED"
    /// Added to the API after this version of the app.
    case other = ""

    public init(from decoder: any Decoder) throws {
      self = Self(rawValue: try decoder.singleValueContainer().decode(String.self)) ?? .other
    }
  }

  public let type: Kind
  public let amountMinor: Int64
  public let createdAt: Date
}

public struct TransferReceipt: Codable, Hashable, Sendable {
  public let transferId: UUID
  public let amountMinor: Int64
  public let currency: String
  public let feeMinor: Int64
  public let counterparty: Person

  public var amount: Money { Money(minorUnits: amountMinor, currency: currency) }
  public var fee: Money { Money(minorUnits: feeMinor, currency: currency) }
}

public struct DepositReceipt: Codable, Hashable, Sendable {
  public let amountMinor: Int64
  public let currency: String

  public var amount: Money { Money(minorUnits: amountMinor, currency: currency) }
}
