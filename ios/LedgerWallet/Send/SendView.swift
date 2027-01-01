import SwiftUI
import WalletKit

/// The steps of sending money, in a sheet. While a payment is unfinished, it shows that one instead:
/// someone who isn't sure about the last payment shouldn't make another.
struct SendView: View {
  let wallet: Wallet
  let profile: Profile

  @State private var model: SendModel
  @Environment(\.dismiss) private var dismiss

  init(wallet: Wallet, profile: Profile) {
    self.wallet = wallet
    self.profile = profile
    _model = State(initialValue: SendModel(payments: wallet.payments, profile: profile))
  }

  var body: some View {
    Group {
      if model.showsPayment {
        payment
      } else {
        NavigationStack {
          SendForm(
            model: model, currency: profile.currency,
            available: wallet.account.snapshot?.balance.available
          )
          .navigationDestination(item: review) { ReviewView(model: model, draft: $0) }
        }
      }
    }
    // While Face ID is asked or the payment is being saved, closing would look like cancelling.
    .interactiveDismissDisabled(model.isConfirming)
    .onChange(of: model.isOver) { _, isOver in
      if isOver { dismiss() }
    }
  }

  private var payment: some View {
    NavigationStack {
      List {
        CurrentPaymentView(payments: wallet.payments)
      }
      .navigationTitle("Payment")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        // "Close" and not "Cancel", because it doesn't stop the payment. A result has "Done".
        if wallet.payments.current?.isFinished == false {
          ToolbarItem(placement: .cancellationAction) {
            Button("Close") { dismiss() }
          }
        }
      }
    }
  }

  /// Going back is the only thing that the navigation itself can change.
  private var review: Binding<PaymentDraft?> {
    Binding {
      model.draft
    } set: { draft in
      if draft == nil { model.leaveReview() }
    }
  }
}
