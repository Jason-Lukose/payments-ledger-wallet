import SwiftUI
import WalletKit

/// The payment that is on its way, being checked, or just finished. Shows nothing if there is none.
/// For transfers and for adding test money, on Home and in the Send sheet.
struct CurrentPaymentView: View {
  let payments: Payments

  var body: some View {
    if let payment = payments.current {
      PaymentSection(payment: payment) {
        Task { await payments.dismiss() }
      }
      .onChange(of: payment.state, initial: true) { PaymentAnnouncer.say(payment) }
    }
  }
}

private struct PaymentSection: View {
  let payment: Payment
  let dismiss: () -> Void

  var body: some View {
    let words = PaymentWords(payment)
    Section {
      VStack(alignment: .leading, spacing: 8) {
        HStack {
          icon.accessibilityHidden(true)
          Text(words.title).accessibilityAddTraits(.isHeader)
        }
        .font(.headline)
        Text(words.text)
      }
      LabeledContent("Amount") { AmountText(amount) }
      if let person {
        LabeledContent("To") {
          Text(person.displayName)
          Text(verbatim: "@" + person.username)
        }
      }
      if let fee {
        LabeledContent("Fee") { AmountText(fee) }
      }
      if payment.isFinished {
        Button("Done", action: dismiss)
      } else {
        Text("You can close this screen or the app. That doesn't cancel the payment.")
          .font(.footnote)
          .foregroundStyle(.secondary)
      }
    }
  }

  @ViewBuilder private var icon: some View {
    switch payment.state {
    case .sending: ProgressView()
    case .checking:
      Image(systemName: "clock.arrow.trianglehead.counterclockwise.rotate.90")
        .foregroundStyle(.orange)
    case .finished(.done): Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
    case .finished(.refused): Image(systemName: "xmark.circle.fill").foregroundStyle(.red)
    case .finished(.unclear):
      Image(systemName: "questionmark.circle.fill").foregroundStyle(.orange)
    }
  }

  // Once there is a receipt, it shows what the server did, and not what the app asked for.

  private var receipt: TransferReceipt? {
    if case .finished(.done(.transfer(let receipt))) = payment.state { receipt } else { nil }
  }

  private var amount: Money {
    if case .finished(.done(.deposit(let receipt))) = payment.state { return receipt.amount }
    return receipt?.amount ?? payment.amount
  }

  private var person: Person? {
    guard case .transfer(let person) = payment.kind else { return nil }
    return receipt?.counterparty ?? person
  }

  private var fee: Money? {
    receipt.flatMap { $0.feeMinor > 0 ? $0.fee : nil }
  }
}

/// What the app says about a payment in each state. Never more than it knows.
private struct PaymentWords {
  let title: String
  let text: String

  init(_ payment: Payment) {
    let isDeposit = payment.kind == .deposit
    switch payment.state {
    case .sending:
      title = isDeposit ? String(localized: "Adding…") : String(localized: "Sending…")
      text = String(localized: "Waiting for the wallet service to confirm.")
    case .checking:
      title = String(localized: "Checking…")
      text =
        isDeposit
        ? String(
          localized:
            "We don't know yet whether the test money was added. Please don't add it again: the app keeps checking."
        )
        : String(
          localized:
            "We don't know yet whether this payment went through. Please don't pay again: the app keeps checking."
        )
    case .finished(.done):
      title = isDeposit ? String(localized: "Added") : String(localized: "Sent")
      text =
        isDeposit
        ? String(localized: "The test money is in your wallet.")
        : String(localized: "The payment went through.")
    case .finished(.refused(let code)):
      title = isDeposit ? String(localized: "Not added") : String(localized: "Not sent")
      text = String(localized: code.refusal) + " " + String(localized: "No money moved.")
    case .finished(.unclear):
      title = String(localized: "Result unclear")
      text =
        isDeposit
        ? String(
          localized:
            "We can't tell whether the test money was added. Look at your activity before you add it again."
        )
        : String(
          localized:
            "We can't tell whether this payment went through. Look at your activity before you pay again."
        )
    }
  }
}

/// Tells VoiceOver about each new state once, although Home and the Send sheet above it may both
/// show the payment.
@MainActor
private enum PaymentAnnouncer {
  private static var last: Payment?

  static func say(_ payment: Payment) {
    guard payment != last else { return }
    last = payment
    let words = PaymentWords(payment)
    announce(words.title + " " + words.text)
  }
}
