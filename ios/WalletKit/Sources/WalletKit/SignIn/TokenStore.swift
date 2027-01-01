import Foundation
import Security
import Synchronization

/// Keeps the tokens of the current sign-in while the app isn't running. Its methods don't suspend,
/// so that a `Session` can check that it hasn't ended and save in one step.
public protocol TokenStore: Sendable {
  /// Nil if there are none, or none that this version of the app can read.
  func load() throws -> Tokens?
  func save(_ tokens: Tokens) throws
  func delete() throws
}

public struct KeychainError: Error, Equatable {
  public let status: OSStatus
}

/// One item in the Keychain, on this phone only. It is readable after the first unlock, so a
/// refresh still works if the screen locks meanwhile.
public struct KeychainTokenStore: TokenStore {

  private let service: String

  public init(service: String = "com.ledgerwallet.app.sign-in") {
    self.service = service
  }

  public func load() throws -> Tokens? {
    var query = item
    query[kSecReturnData] = true
    var result: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &result)
    if status == errSecItemNotFound { return nil }
    try check(status)
    return (result as? Data).flatMap { try? JSONDecoder().decode(Tokens.self, from: $0) }
  }

  public func save(_ tokens: Tokens) throws {
    let values: [CFString: Any] = [
      kSecValueData: try JSONEncoder().encode(tokens),
      kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
    ]
    // Replaced in one step. Deleting first could leave nothing if the app is killed in between.
    var status = SecItemUpdate(item as CFDictionary, values as CFDictionary)
    if status == errSecItemNotFound {
      status = SecItemAdd(item.merging(values) { $1 } as CFDictionary, nil)
    }
    try check(status)
  }

  public func delete() throws {
    let status = SecItemDelete(item as CFDictionary)
    if status != errSecItemNotFound { try check(status) }
  }

  private var item: [CFString: Any] {
    [
      kSecClass: kSecClassGenericPassword,
      kSecAttrService: service,
      kSecAttrAccount: "tokens",
      kSecAttrSynchronizable: false,
      kSecUseDataProtectionKeychain: true,
    ]
  }

  private func check(_ status: OSStatus) throws {
    if status != errSecSuccess { throw KeychainError(status: status) }
  }
}

/// Forgets everything when the app ends. For tests and previews.
public final class InMemoryTokenStore: TokenStore {
  private let tokens: Mutex<Tokens?>

  public init(_ tokens: Tokens? = nil) {
    self.tokens = Mutex(tokens)
  }

  public func load() -> Tokens? { tokens.withLock { $0 } }
  public func save(_ tokens: Tokens) { self.tokens.withLock { $0 = tokens } }
  public func delete() { tokens.withLock { $0 = nil } }
}
