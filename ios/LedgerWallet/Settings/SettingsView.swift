import SwiftUI
import WalletKit

struct SettingsView: View {
  let signIn: SignInModel
  let limit: ApprovalLimit
  let profile: Profile

  var body: some View {
    List {
      Text("Signed in as \(profile.displayName)")
      Button("Sign out") {
        Task { await signIn.signOut() }
      }
    }
    .navigationTitle("Settings")
  }
}
