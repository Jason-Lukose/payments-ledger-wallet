import SwiftUI
import WalletKit

@main
struct LedgerWalletApp: App {
  @State private var signIn = Self.makeSignIn()

  var body: some Scene {
    WindowGroup {
      StartView(signIn: signIn)
        .task { await signIn.start() }
    }
  }

  private static func makeSignIn() -> SignInModel {
    let servers = Servers()
    let transport = NetworkTransport()
    return SignInModel(
      server: SignInServer(issuer: servers.signIn, transport: transport),
      apiURL: servers.api, transport: transport, browser: SystemBrowser(),
      store: KeychainTokenStore())
  }
}
