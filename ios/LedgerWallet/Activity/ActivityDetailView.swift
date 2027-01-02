import SwiftUI
import WalletKit

/// One line of activity, and the history of the transfer or hold behind it.
struct ActivityDetailView: View {
  @State private var detail: ActivityDetail
  @State private var attempt = 1

  init(detail: ActivityDetail) {
    _detail = State(initialValue: detail)
  }

  var body: some View {
    List {
      summary
      switch detail.state {
      case .nothingMore:
        EmptyView()
      case .loading:
        ProgressView("Loading details").frame(maxWidth: .infinity)
      case .transfer(let transfer):
        about(transfer)
        history(
          transfer.history, isIncoming: transfer.direction == .received,
          amount: transfer.amount(of:))
      case .hold(let hold):
        about(hold)
        history(hold.history, isIncoming: hold.role == .payee, amount: hold.amount(of:))
      case .notFound:
        Text("There are no more details about this payment.")
      case .failed(let error):
        Section {
          Text(error.explanation)
          Button("Try again") { attempt += 1 }
        }
      }
      Section {
        LabeledContent("Reference") {
          Text(detail.item.entryId.uuidString.lowercased())
            .font(.footnote.monospaced())
            .textSelection(.enabled)
        }
      }
    }
    .navigationTitle("Details")
    .navigationBarTitleDisplayMode(.inline)
    .task(id: attempt) { await detail.load() }
  }

  private var summary: some View {
    Section {
      VStack(spacing: 4) {
        AmountText(detail.item.amount, withSign: true)
          .font(.largeTitle.bold())
          .lineLimit(1)
          .minimumScaleFactor(0.5)
        Text(detail.item.kind)
          .foregroundStyle(.secondary)
          .multilineTextAlignment(.center)
      }
      .frame(maxWidth: .infinity)
      // Otherwise the line below would start where the centred text does.
      .alignmentGuide(.listRowSeparatorLeading) { _ in 0 }
      .accessibilityElement(children: .combine)
      if let person = detail.item.counterparty {
        LabeledContent("Name", value: person.displayName)
        LabeledContent("Username", value: person.username)
      }
      LabeledContent("Date", value: detail.item.createdAt.forActivity)
    }
  }

  private func about(_ transfer: TransferDetails) -> some View {
    Section("Transfer") {
      LabeledContent(transfer.direction == .sent ? "Sent" : "Received") {
        AmountText(transfer.amount)
      }
      if let fee = transfer.fee {
        LabeledContent("Fee") { AmountText(fee) }
      }
      if transfer.refundedMinor != 0 {
        LabeledContent("Refunded in total") { AmountText(transfer.refunded) }
      }
    }
  }

  private func about(_ hold: HoldDetails) -> some View {
    Section("Hold") {
      LabeledContent("Held") { AmountText(hold.amount) }
      if let captured = hold.captured {
        LabeledContent(hold.role == .payer ? "Paid" : "Received") { AmountText(captured) }
      }
    }
  }

  private func history(
    _ events: [HistoryEvent], isIncoming: Bool, amount: @escaping (HistoryEvent) -> Money
  ) -> some View {
    Section("History") {
      // By position: two refunds of the same amount at the same time would be equal.
      ForEach(Array(events.enumerated()), id: \.offset) { _, event in
        LabeledContent {
          AmountText(amount(event))
        } label: {
          Text(event.type.name(isIncoming: isIncoming))
          Text(event.createdAt.forActivity)
        }
        .accessibilityElement(children: .combine)
      }
    }
  }
}
