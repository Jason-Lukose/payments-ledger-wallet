import Foundation
import WalletKit

/// Where the app keeps things on this phone.
struct PhoneStorage {
  var tokens: any TokenStore = KeychainTokenStore()
  var folder = WalletStore.defaultFolder
  var settings = UserDefaults.standard

  static func forThisLaunch() -> PhoneStorage {
    #if DEBUG
      if let test = forScreenTest() { return test }
    #endif
    return PhoneStorage()
  }

  #if DEBUG
    /// Screen tests start signed in, to a fake server of their own, and with empty storage. Starting
    /// again with the same name finds what the last start left behind. Not in the release build.
    private static func forScreenTest() -> PhoneStorage? {
      guard let name = ProcessInfo.processInfo.environment["LEDGER_WALLET_ScreenTest"],
        let settings = UserDefaults(suiteName: "screen-test-" + name)
      else { return nil }
      settings.set(true, forKey: "signedIn")
      // In the Keychain, so that a restart without a network still knows whose wallet this is.
      let tokens = KeychainTokenStore(service: "screen-test-" + name)
      if (try? tokens.load()) == nil {
        try? tokens.save(
          Tokens(accessToken: "fake", accessTokenExpiry: .distantFuture, refreshToken: "fake"))
      }
      return PhoneStorage(
        tokens: tokens,
        folder: URL.temporaryDirectory.appending(path: "ScreenTests/" + name), settings: settings)
    }
  #endif
}
