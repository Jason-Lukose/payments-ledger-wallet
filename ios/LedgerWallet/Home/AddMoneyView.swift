import SwiftUI
import WalletKit

/// A sheet to add test money. The result appears on Home, in `CurrentPaymentView`.
struct AddMoneyView: View {
  @State private var model: AddMoney
  @Environment(\.dismiss) private var dismiss

  init(payments: Payments, currency: String) {
    _model = State(initialValue: AddMoney(payments: payments, currency: currency))
  }

  var body: some View {
    AmountSheet(
      title: "Add test money", action: "Add", text: $model.text, isBusy: model.isConfirming,
      problem: model.problem?.explanation(maximum: model.maximum),
      hint: "Test money only. At most \(model.maximum.formatted()) at a time."
    ) {
      if await model.confirm() { dismiss() }
    }
  }
}

extension AddMoney.Problem {
  fileprivate func explanation(maximum: Money) -> LocalizedStringResource? {
    switch self {
    case .amount(let problem): problem.explanation
    case .aboveMaximum: "You can add at most \(maximum.formatted()) at a time."
    case .notStarted(let problem): problem.explanation
    }
  }
}
