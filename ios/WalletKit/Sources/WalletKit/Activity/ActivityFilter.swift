/// What the list of activity can be narrowed to. The server does the filtering: this phone has only
/// the pages it has loaded.
public enum ActivityFilter: CaseIterable, Hashable, Sendable {
  case all
  case transfers
  case deposits
  case refunds
  /// Payments out of money that was held first.
  case captures
  case fees

  /// Empty for all of them, as the API has it.
  public var types: [ActivityType] {
    switch self {
    case .all: []
    case .transfers: [.transfer]
    case .deposits: [.deposit]
    // To a person both mean that a payment was undone.
    case .refunds: [.refund, .reversal]
    case .captures: [.capture]
    case .fees: [.fee]
    }
  }

  func includes(_ item: ActivityItem) -> Bool {
    types.isEmpty || types.contains(item.type)
  }
}
