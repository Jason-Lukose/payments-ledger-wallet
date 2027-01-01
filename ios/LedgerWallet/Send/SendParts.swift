import SwiftUI
import WalletKit

/// Who was found, so that the person can check that it is the right one.
struct PersonRow: View {
  let person: Person

  var body: some View {
    Label {
      VStack(alignment: .leading) {
        Text(person.displayName)
        Text(verbatim: "@" + person.username).font(.subheadline).foregroundStyle(.secondary)
      }
    } icon: {
      Image(systemName: "person.crop.circle.fill.badge.checkmark").foregroundStyle(.tint)
    }
    .accessibilityElement(children: .combine)
  }
}

/// Something the person should correct. VoiceOver says it at once, wherever its focus is.
struct ProblemText: View {
  private let text: String

  init(_ explanation: LocalizedStringResource) {
    text = String(localized: explanation)
  }

  var body: some View {
    Label {
      Text(text)
    } icon: {
      Image(systemName: "exclamationmark.circle.fill").foregroundStyle(.red)
    }
    .onChange(of: text, initial: true) { _, text in announce(text) }
  }
}

/// High priority, because VoiceOver is often still reading the button that was just tapped.
@MainActor
func announce(_ text: String) {
  var announcement = AttributedString(text)
  announcement.accessibilitySpeechAnnouncementPriority = .high
  AccessibilityNotification.Announcement(announcement).post()
}

extension SendModel.RecipientProblem {
  var explanation: LocalizedStringResource {
    switch self {
    case .missing: "Enter a username, then tap Find."
    case .nobody: ErrorCode.recipientNotFound.refusal
    case .yourself: ErrorCode.sameAccount.refusal
    case .noResult(let error): error.explanation
    }
  }
}
