import SwiftUI
import WalletKit

/// Stands in until there is sign-in.
struct StartView: View {
  var body: some View {
    ContentUnavailableView(
      "Test Wallet", systemImage: "wallet.bifold",
      description: Text("Test money only. Sign-in comes next."))
  }
}
