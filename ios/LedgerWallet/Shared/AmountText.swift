import SwiftUI
import WalletKit

/// Every amount in the app is shown with this.
struct AmountText: View {
  private let text: String

  init(_ amount: Money, withSign: Bool = false) {
    text = withSign ? amount.formattedWithSign() : amount.formatted()
  }

  var body: some View {
    // Digits of equal width, so that amounts line up in a list.
    Text(text).monospacedDigit()
  }
}
