import SwiftUI
import WalletKit

/// A sheet to change the approval limit.
struct LimitView: View {
  @State private var model: LimitChange
  @Environment(\.dismiss) private var dismiss

  init(limit: ApprovalLimit, currency: String) {
    _model = State(initialValue: LimitChange(limit: limit, currency: currency))
  }

  var body: some View {
    AmountSheet(
      title: "Approval limit", action: "Save", text: $model.text, isBusy: model.isSaving,
      problem: model.problem?.explanation,
      hint: "A higher limit needs Face ID or your passcode. A lower one doesn't."
    ) {
      if await model.save() { dismiss() }
    }
  }
}

extension LimitChange.Problem {
  fileprivate var explanation: LocalizedStringResource? {
    switch self {
    case .amount(let problem): problem.explanation
    case .notChanged(.notApproved): "Not confirmed. The limit hasn't changed."
    case .notChanged(.noPasscode):
      "A higher limit needs Face ID or a passcode, and this phone has none. The limit hasn't changed."
    }
  }
}
