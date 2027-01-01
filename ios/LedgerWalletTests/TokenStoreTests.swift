import Foundation
import Security
import Testing
import WalletKit

@testable import LedgerWallet

/// These need the real Keychain, so they run inside the app in a simulator. They use an item of
/// their own, not the app's.
@MainActor
@Suite(.serialized)
struct TokenStoreTests {
  private let service = "com.ledgerwallet.app.tests"
  private let store: KeychainTokenStore

  init() throws {
    store = KeychainTokenStore(service: service)
    try store.delete()
  }

  private func tokens(_ name: String) -> Tokens {
    Tokens(
      accessToken: "access-\(name)", accessTokenExpiry: Date(timeIntervalSince1970: 1),
      refreshToken: "refresh-\(name)")
  }

  /// The attributes of every item of these tests, synchronised or not.
  private func items() throws -> [[String: Any]] {
    let query: [CFString: Any] = [
      kSecClass: kSecClassGenericPassword, kSecAttrService: service,
      kSecAttrSynchronizable: kSecAttrSynchronizableAny, kSecMatchLimit: kSecMatchLimitAll,
      kSecReturnAttributes: true,
    ]
    var result: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &result)
    if status == errSecItemNotFound { return [] }
    try #require(status == errSecSuccess)
    return try #require(result as? [[String: Any]])
  }

  @Test func savesReplacesAndDeletes() throws {
    #expect(try store.load() == nil)
    try store.save(tokens("1"))
    #expect(try store.load() == tokens("1"))

    try store.save(tokens("2"))
    #expect(try store.load() == tokens("2"))
    #expect(try items().count == 1)

    try store.delete()
    #expect(try store.load() == nil)
    #expect(try items().isEmpty)
    // Nothing to delete is not an error.
    try store.delete()
  }

  @Test func staysOnThisPhone() throws {
    // Replacing must not change it either.
    for name in ["1", "2"] {
      try store.save(tokens(name))
      let item = try #require(try items().first)
      #expect(item[kSecAttrSynchronizable as String] as? Bool == false)
      #expect(
        item[kSecAttrAccessible as String] as? String
          == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    }
  }

  /// Deleting the app removes its settings but not its Keychain items.
  @Test func isEmptiedAtTheFirstLaunchAfterAReinstall() async throws {
    try store.save(tokens("1"))
    let name = "com.ledgerwallet.app.tests.reinstalled"
    let emptySettings = try #require(UserDefaults(suiteName: name))
    defer { emptySettings.removePersistentDomain(forName: name) }

    let nowhere = try #require(URL(string: "http://localhost:1"))
    let model = SignInModel(
      server: SignInServer(issuer: nowhere, transport: NoNetwork()), apiURL: nowhere,
      transport: NoNetwork(), browser: SystemBrowser(), store: store,
      walletStore: try WalletStore.open(
        in: URL.temporaryDirectory.appending(path: "TokenStoreTests/\(UUID())")),
      limit: ApprovalLimit(defaults: emptySettings), connectivity: NetworkConnectivity(),
      defaults: emptySettings)
    await model.start()

    #expect(try items().isEmpty)
    guard case .signedOut = model.state else {
      Issue.record("Still signed in")
      return
    }
  }
}

private struct NoNetwork: Transport {
  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    throw URLError(.notConnectedToInternet)
  }
}
