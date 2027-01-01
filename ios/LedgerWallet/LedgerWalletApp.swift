import SwiftUI
import WalletKit

@main
struct LedgerWalletApp: App {
  /// Nil if the payments on this phone can't be read.
  @State private var signIn = try? Self.makeSignIn()
  @Environment(\.scenePhase) private var phase

  var body: some Scene {
    WindowGroup {
      if let signIn {
        StartView(signIn: signIn)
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

  private static func makeSignIn() throws -> SignInModel {
    let servers = Servers()
    let transport = NetworkTransport()
    return SignInModel(
      server: SignInServer(issuer: servers.signIn, transport: transport),
      apiURL: servers.api, transport: transport, browser: SystemBrowser(),
      store: KeychainTokenStore(), walletStore: try WalletStore.open(), limit: ApprovalLimit(),
      connectivity: NetworkConnectivity())
  }
}
