import SwiftUI
import WalletKit

struct ActivityView: View {
  let wallet: Wallet
  let profile: Profile

  var body: some View {
    Text("Activity")
      .navigationTitle("Activity")
  }
}
