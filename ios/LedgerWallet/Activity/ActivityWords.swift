import Foundation
import WalletKit

// What a line of activity is called. The words say which way the money went, so that nobody has to
// rely on a colour or a sign.

extension ActivityItem {
  private var isIncoming: Bool { amountMinor >= 0 }

  var kind: LocalizedStringResource {
    switch type {
    case .deposit: "Test money added"
    case .transfer: isIncoming ? "Received" : "Sent"
    case .refund: isIncoming ? "Refund received" : "Refund sent"
    case .reversal: isIncoming ? "Returned by a reversal" : "Taken back by a reversal"
    case .capture: isIncoming ? "Received from a hold" : "Paid from a hold"
    case .fee: "Fee"
    case .other: "Other activity"
    }
  }

  var symbol: String {
    switch type {
    case .deposit: "plus"
    case .transfer: isIncoming ? "arrow.down.left" : "arrow.up.right"
    case .refund: "arrow.uturn.backward"
    case .reversal: "arrow.counterclockwise"
    case .capture: "lock.open"
    case .fee: "percent"
    case .other: "ellipsis"
    }
  }

  /// One sentence for VoiceOver, such as "Sent, Bob Example, -$5.00, 30 December at 18:00".
  var spoken: String {
    [
      String(localized: kind), counterparty?.displayName, amount.formattedWithSign(),
      createdAt.forActivity,
    ].compactMap(\.self).joined(separator: ", ")
  }
}

extension ActivityFilter {
  var name: LocalizedStringResource {
    switch self {
    case .all: "All activity"
    case .transfers: "Sent and received"
    case .deposits: "Test money added"
    case .refunds: "Refunds and reversals"
    case .captures: "Paid from holds"
    case .fees: "Fees"
    }
  }
}

extension HistoryEvent.Kind {
  /// Transfers and holds share "reversed", and it means the same for both.
  func name(isIncoming: Bool) -> LocalizedStringResource {
    switch self {
    case .sent: isIncoming ? "Received" : "Sent"
    case .refunded: "Refunded"
    case .reversed: "Reversed"
    case .created: "Money held"
    case .captured: "Paid from the hold"
    case .released: "Hold released"
    case .expired: "Hold expired"
    case .other: "Other change"
    }
  }
}

extension Date {
  /// With the year only if it isn't this one.
  var forActivity: String {
    let style = Date.FormatStyle.dateTime.day().month().hour().minute()
    return Calendar.current.isDate(self, equalTo: .now, toGranularity: .year)
      ? formatted(style) : formatted(style.year())
  }
}
