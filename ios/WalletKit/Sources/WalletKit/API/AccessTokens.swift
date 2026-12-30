/// Where the API client gets its access token.
public protocol AccessTokens: Sendable {
  func current() async throws -> String
  /// A newer token than `rejected`, which the server just refused. Many requests may ask at once.
  func replacement(for rejected: String) async throws -> String
}
