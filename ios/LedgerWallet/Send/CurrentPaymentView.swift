import SwiftUI
import WalletKit

/// The payment that is on its way, being checked, or just finished. Shows nothing if there is none.
/// For transfers and for adding test money, on Home and in the Send sheet.
struct CurrentPaymentView: View {
  let payments: Payments

  var body: some View {
    EmptyView()
  }
}
