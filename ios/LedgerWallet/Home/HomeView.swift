import SwiftUI
import WalletKit

struct HomeView: View {
  let wallet: Wallet
  let profile: Profile

  @State private var isSending = false

  var body: some View {
    List {
      CurrentPaymentView(payments: wallet.payments)
      if let snapshot = wallet.account.snapshot {
        AmountText(snapshot.balance.available).font(.largeTitle.bold())
      }
      Button("Send") { isSending = true }
    }
    .navigationTitle("Home")
    .sheet(isPresented: $isSending) {
      SendView(wallet: wallet, profile: profile)
    }
  }
}
