import SwiftUI
import WalletKit

/// The last step before money moves. It shows one draft, and confirms exactly that one.
struct ReviewView: View {
  let model: SendModel
  let draft: PaymentDraft

  var body: some View {
    List {
      Section {
        if case .transfer(let person) = draft.kind {
          LabeledContent("To") { Text(person.displayName) }
          LabeledContent("Username") { Text(verbatim: "@" + person.username) }
        }
        LabeledContent("Amount") {
          AmountText(draft.amount).font(.title2.bold()).foregroundStyle(.primary)
        }
      } footer: {
        if let limit = model.approvalLimit(for: draft) {
          Text(
            "You'll be asked for Face ID or your passcode, because this is more than \(limit.formatted())."
          )
        }
      }
      if let explanation = model.notStarted?.explanation {
        Section { ProblemText(explanation) }
      }
      Section {
        Button {
          Task { await model.confirm(draft) }
        } label: {
          Text("Send \(draft.amount.formatted())").frame(maxWidth: .infinity)
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.large)
        .disabled(model.isConfirming)
        .listRowInsets(EdgeInsets())
        .listRowBackground(Color.clear)
      }
    }
    .navigationTitle("Review")
    .navigationBarTitleDisplayMode(.inline)
    // Going back now would look like cancelling, but the payment may be about to start.
    .navigationBarBackButtonHidden(model.isConfirming)
  }
}
