import Foundation

/// What Keycloak hands out for one sign-in.
public struct Tokens: Codable, Equatable, Sendable {
  /// Sent with every request to the API.
  public let accessToken: String
  public let accessTokenExpiry: Date
  /// Buys the next pair of tokens, once.
  public let refreshToken: String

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
