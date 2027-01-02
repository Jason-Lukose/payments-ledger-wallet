import SwiftUI
import WalletKit

@main
struct LedgerWalletApp: App {
  /// Nil if the payments on this phone can't be read.
  @State private var signIn: SignInModel?
  @State private var limit: ApprovalLimit
  @Environment(\.scenePhase) private var phase

  var body: some Scene {
    WindowGroup {
      if let signIn {
        RootView(signIn: signIn, limit: limit)
          .task { await signIn.start() }
          .onChange(of: phase) { _, phase in
            if phase == .active {
              Task { await signIn.cameToForeground() }
            }
          }
      } else {
        // Nothing is deleted: an unfinished payment may be inside. And without it, the app could
        // let someone pay a second time.
        ContentUnavailableView(
          "Can't open your wallet", systemImage: "exclamationmark.triangle",
          description: Text("Close the app and open it again. If that doesn't help, update it."))
      }
    }
  }

  init() {
    let phone = PhoneStorage.forThisLaunch()
    let limit = ApprovalLimit(defaults: phone.settings)
    _limit = State(initialValue: limit)
    _signIn = State(initialValue: try? Self.makeSignIn(phone, limit))
  }

  private static func makeSignIn(
    _ phone: PhoneStorage, _ limit: ApprovalLimit
  ) throws -> SignInModel {
    let servers = Servers()
    let transport = NetworkTransport()
    return SignInModel(
      server: SignInServer(issuer: servers.signIn, transport: transport),
      apiURL: servers.api, transport: transport, browser: SystemBrowser(),
      store: phone.tokens, walletStore: try WalletStore.open(in: phone.folder), limit: limit,
      connectivity: NetworkConnectivity(), defaults: phone.settings)
  }
}
