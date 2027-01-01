import SwiftUI
import WalletKit

/// One line of activity, on Home and in Activity.
struct ActivityRow: View {
  let item: ActivityItem

  @Environment(\.dynamicTypeSize) private var textSize
  @ScaledMetric private var iconWidth: CGFloat = 28

  var body: some View {
    Group {
      // Large text needs the whole width.
      if textSize.isAccessibilitySize {
        VStack(alignment: .leading) {
          icon
          description
          amount
        }
      } else {
        HStack(spacing: 12) {
          icon.frame(width: iconWidth)
          description
          Spacer()
          amount
        }
      }
    }
    .accessibilityElement(children: .ignore)
    .accessibilityLabel(item.spoken)
  }

  private var icon: some View {
    Image(systemName: item.symbol).foregroundStyle(.tint)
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
