import SwiftUI
import WalletKit

/// Sign in, see who is signed in, and sign out. Home replaces the signed-in part.
struct StartView: View {
  let signIn: SignInModel

  var body: some View {
    // Scrolls, so that nothing is cut off with the largest text sizes.
    ScrollView {
      VStack(spacing: 24) {
        Image(systemName: "wallet.bifold")
          .font(.largeTitle)
          .accessibilityHidden(true)
        Text("Test Wallet").font(.title.bold())
          .accessibilityAddTraits(.isHeader)
        content
        if let message = signIn.message {
          Text(Self.text(message))
            .multilineTextAlignment(.center)
        }
      }
      .frame(maxWidth: .infinity)
      .padding()
    }
    .defaultScrollAnchor(.center)
    // VoiceOver doesn't notice new text by itself.
    .onChange(of: signIn.message) { _, message in
      if let message {
        AccessibilityNotification.Announcement(String(localized: Self.text(message))).post()
      }
    }
  }

  @ViewBuilder private var content: some View {
    switch signIn.state {
    case .starting, .signingOut:
      ProgressView()
    case .signedOut, .signingIn:
      Text("Test money only.").foregroundStyle(.secondary)
      Button("Sign in") {
        Task { await signIn.signIn() }
      }
      .buttonStyle(.borderedProminent)
      .controlSize(.large)
      .disabled(isSigningIn)
    case .signedIn:
      if let profile = signIn.profile {
        Text("Signed in as \(profile.displayName)")
      } else if signIn.message == nil {
        ProgressView("Loading your wallet")
      } else {
        Button("Try again") {
          Task { await signIn.loadProfile() }
        }
      }
      Button("Sign out") {
        Task { await signIn.signOut() }
      }
      .buttonStyle(.bordered)
    }
  }

  private var isSigningIn: Bool {
    if case .signingIn = signIn.state { true } else { false }
  }

  private static func text(_ message: SignInModel.Message) -> LocalizedStringResource {
    switch message {
    case .noConnection: "Can't connect. Check your internet connection and try again."
    case .signInFailed: "Sign-in didn't work. Please try again."
    case .signInExpired: "Your sign-in has expired. Please sign in again."
    case .serverProblem: "The wallet service has a problem. Please try again later."
    }
  }
}
