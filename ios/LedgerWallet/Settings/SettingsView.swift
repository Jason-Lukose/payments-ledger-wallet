import SwiftUI
import WalletKit

struct SettingsView: View {
  let signIn: SignInModel
  let limit: ApprovalLimit
  let profile: Profile

  @State private var isChangingLimit = false
  @State private var isAskingToSignOut = false

  var body: some View {
    List {
      Section {
        Text("Signed in as \(profile.displayName)")
        LabeledContent("Username", value: profile.username)
      }
      Section {
        LabeledContent("Approval limit") { AmountText(limit.amount) }
        Button("Change limit") { isChangingLimit = true }
      } footer: {
        Text("To send more than this, you need Face ID or your passcode. It applies to this phone.")
      }
      Section {
        Button("Sign out") {
          if signIn.wallet?.hasUnfinishedPayment == true {
            isAskingToSignOut = true
          } else {
            signOut()
          }
        }
      } footer: {
        Text("Test money only. It has no real value.")
      }
    }
    .navigationTitle("Settings")
    .sheet(isPresented: $isChangingLimit) {
      LimitView(limit: limit, currency: profile.currency)
    }
    .alert("Your payment isn't finished", isPresented: $isAskingToSignOut) {
      Button("Sign out", action: signOut)
      Button("Cancel", role: .cancel) {}
    } message: {
      Text(
        """
        Its result isn't known yet. It stays on this phone, and continues the next time you sign in \
        here as \(profile.username).
        """)
    }
  }

  private func signOut() {
    Task { await signIn.signOut() }
  }
}
