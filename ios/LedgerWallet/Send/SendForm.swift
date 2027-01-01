import SwiftUI
import WalletKit

/// The first step: who gets the money, and how much.
struct SendForm: View {
  @Bindable var model: SendModel
  let currency: String
  /// The last known balance. Nil if there was none yet.
  let available: Money?

  private enum Field { case username, amount }

  @FocusState private var focus: Field?
  @Environment(\.dismiss) private var dismiss

  var body: some View {
    Form {
      recipient
      amount
    }
    .navigationTitle("Send")
    .navigationBarTitleDisplayMode(.inline)
    .toolbar {
      ToolbarItem(placement: .cancellationAction) {
        Button("Cancel") { dismiss() }
      }
      // At the top, because the keyboard would cover it at the bottom.
      ToolbarItem(placement: .confirmationAction) {
        Button("Review", action: review)
          .disabled(model.recipient == .searching)
      }
    }
    .defaultFocus($focus, .username)
    .onChange(of: focus) { old, _ in
      if old == .username, !model.username.isEmpty { find() }
      if old == .amount { model.amountEntered() }
    }
    .onChange(of: model.recipient) { _, recipient in
      guard case .found(let person) = recipient else { return }
      announce("Found \(person.displayName), username \(person.username)")
      if model.amountText.isEmpty { focus = .amount }
    }
  }

  private var recipient: some View {
    Section("To") {
      HStack {
        TextField("Username", text: $model.username)
          .textInputAutocapitalization(.never)
          .autocorrectionDisabled()
          .keyboardType(.twitter)  // Has "@" and "_" on its first page.
          .submitLabel(.search)
          .focused($focus, equals: .username)
          .onSubmit(find)
        if model.recipient == .searching {
          ProgressView().accessibilityLabel("Searching")
        } else {
          Button("Find", action: find)
            .disabled(model.username.isEmpty)
        }
      }
      .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
      switch model.recipient {
      case .found(let person): PersonRow(person: person)
      case .problem(let problem): ProblemText(problem.explanation)
      case .notChosen, .searching: EmptyView()
      }
    }
  }

  private var amount: some View {
    Section("Amount") {
      HStack {
        TextField("Amount", text: $model.amountText)
          .keyboardType(.decimalPad)
          .focused($focus, equals: .amount)
        Text(currency).foregroundStyle(.secondary)
      }
      .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
      if let problem = model.amountProblem {
        ProblemText(problem.explanation ?? "Enter an amount.")
      }
      if let available {
        LabeledContent("Available") { AmountText(available) }
        if model.isMore(than: available) {
          Label(
            "This is more than your last known balance.", systemImage: "info.circle"
          )
          .font(.footnote)
          .foregroundStyle(.secondary)
        }
      }
    }
  }

  private func review() {
    model.startReview()
    guard model.draft == nil else { return }
    // Something is missing. Go to it, and don't let the keyboard cover what is said about it.
    if case .found = model.recipient { focus = nil } else { focus = .username }
  }

  private func find() {
    Task { await model.findRecipient() }
  }
}
