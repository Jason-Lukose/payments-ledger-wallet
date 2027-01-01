import SwiftUI
import WalletKit

/// One line of activity, on Home and in Activity.
struct ActivityRow: View {
  let item: ActivityItem

  var body: some View {
    LabeledContent {
      AmountText(item.amount, withSign: true)
    } label: {
      Text(item.counterparty?.displayName ?? "")
      Text(item.createdAt, format: .dateTime.day().month().hour().minute())
    }
  }
}
