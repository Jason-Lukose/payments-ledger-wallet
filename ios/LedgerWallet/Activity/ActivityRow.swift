import SwiftUI
import WalletKit

/// One line of activity, on Home and in Activity.
struct ActivityRow: View {
  let item: ActivityItem

  @Environment(\.dynamicTypeSize) private var textSize
  @ScaledMetric private var iconWidth: CGFloat = 28

  var body: some View {
    HStack(spacing: 12) {
      Image(systemName: item.symbol)
        .foregroundStyle(.tint)
        .frame(width: iconWidth)
      // Large text needs the whole width, so the amount goes below.
      if textSize.isAccessibilitySize {
        VStack(alignment: .leading) {
          description
          amount
        }
      } else {
        description
        Spacer()
        amount
      }
    }
    .accessibilityElement(children: .ignore)
    .accessibilityLabel(item.spoken)
  }

  private var description: some View {
    VStack(alignment: .leading, spacing: 2) {
      if let name = item.counterparty?.displayName {
        Text(name)
        Text(item.kind).font(.subheadline).foregroundStyle(.secondary)
      } else {
        Text(item.kind)
      }
      Text(item.createdAt.forActivity).font(.subheadline).foregroundStyle(.secondary)
    }
  }

  private var amount: some View {
    AmountText(item.amount, withSign: true)
      .fontWeight(.medium)
      // A long name may wrap. An amount must stay readable in one piece.
      .lineLimit(1)
      .minimumScaleFactor(0.5)
      .layoutPriority(1)
  }
}
