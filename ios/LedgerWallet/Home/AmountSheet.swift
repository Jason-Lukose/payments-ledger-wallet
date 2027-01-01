import SwiftUI

/// A small sheet that asks for one amount. For adding test money and for the approval limit.
struct AmountSheet: View {
  let title: LocalizedStringResource
  let action: LocalizedStringResource
  @Binding var text: String
  let isBusy: Bool
  let problem: LocalizedStringResource?
  let hint: LocalizedStringResource
  let confirm: () async -> Void

  @Environment(\.dismiss) private var dismiss
  @FocusState private var isTyping: Bool

  var body: some View {
    NavigationStack {
      Form {
        Section {
          TextField("Amount", text: $text)
            .keyboardType(.decimalPad)
            .focused($isTyping)
            .font(.title)
          if let problem {
            Label {
              Text(problem)
            } icon: {
              Image(systemName: "exclamationmark.triangle")
            }
          }
        } footer: {
          Text(hint)
        }
      }
      .navigationTitle(Text(title))
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button("Cancel") { dismiss() }
        }
        ToolbarItem(placement: .confirmationAction) {
          Button(action) {
            Task { await confirm() }
          }
          .disabled(text.isEmpty || isBusy)
        }
      }
    }
    .onAppear { isTyping = true }
    // VoiceOver doesn't notice new text by itself.
    .onChange(of: problem) { _, problem in
      if let problem {
        AccessibilityNotification.Announcement(String(localized: problem)).post()
      }
    }
  }
}
