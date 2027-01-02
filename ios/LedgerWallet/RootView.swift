import SwiftUI
import WalletKit

/// Sign-in until there is a wallet, then the tabs.
struct RootView: View {
  let signIn: SignInModel
  let limit: ApprovalLimit

  var body: some View {
    if let wallet = signIn.wallet, let profile = signIn.profile {
      WalletTabs(signIn: signIn, limit: limit, wallet: wallet, profile: profile)
        // The next person starts with fresh screens: nothing typed, scrolled or opened remains.
        .id(ObjectIdentifier(wallet))
    } else {
      SignInView(signIn: signIn)
    }
  }
}

private struct WalletTabs: View {
  let signIn: SignInModel
  let limit: ApprovalLimit
  let wallet: Wallet
  let profile: Profile

  var body: some View {
    TabView {
      Tab("Home", systemImage: "house") {
        NavigationStack { HomeView(wallet: wallet, profile: profile) }
      }
      Tab("Activity", systemImage: "list.bullet") {
        NavigationStack { ActivityView(wallet: wallet, profile: profile) }
      }
      Tab("Settings", systemImage: "gearshape") {
        NavigationStack { SettingsView(signIn: signIn, limit: limit, profile: profile) }
      }
    }
    .task(id: wallet.payments.current?.isFinished) {
      // At the start, and again whenever a payment has just ended.
      await wallet.account.refresh()
    }
  }
}
