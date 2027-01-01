import Foundation

/// What Keycloak hands out for one sign-in, and whose it is.
public struct Tokens: Codable, Equatable, Sendable {
  /// Sent with every request to the API.
  public let accessToken: String
  public let accessTokenExpiry: Date
  /// Buys the next pair of tokens, once.
  public let refreshToken: String
  /// Who signed in, once the API has said so. Kept together with the tokens, so that without a
  /// network the app knows whose wallet this is, and can never pair one person with the tokens of
  /// another.
  public internal(set) var profile: Profile?

  public init(accessToken: String, accessTokenExpiry: Date, refreshToken: String) {
    self.accessToken = accessToken
    self.accessTokenExpiry = accessTokenExpiry
    self.refreshToken = refreshToken
  }
}

// Printing a value shows all its fields unless it says otherwise. Tokens must never reach a log.
extension Tokens: CustomStringConvertible, CustomReflectable {
  public var description: String { "Tokens(hidden)" }
  public var customMirror: Mirror { Mirror(self, children: []) }
}
