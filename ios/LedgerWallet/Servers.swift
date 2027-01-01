import Foundation

/// Where the app's servers are. The addresses come from the build configuration.
struct Servers {
  let api: URL
  let signIn: URL

  init() {
    api = Self.address("APIURL")
    signIn = Self.address("SignInURL")
  }

  private static func address(_ key: String) -> URL {
    #if DEBUG
      // For `make ios-e2e`, which starts a backend of its own. Not in the release build, where
      // another address could collect passwords.
      if let text = ProcessInfo.processInfo.environment["LEDGER_WALLET_" + key],
        let url = URL(string: text)
      {
        return url
      }
    #endif
    guard let text = Bundle.main.object(forInfoDictionaryKey: key) as? String,
      let url = URL(string: text)
    else { preconditionFailure("\(key) is missing from the build configuration") }
    return url
  }
}
