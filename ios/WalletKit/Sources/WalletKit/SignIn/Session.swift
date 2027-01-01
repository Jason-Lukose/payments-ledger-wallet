import Foundation

/// One person's sign-in, from the first tokens until sign-out. Once it has ended it only ever
/// throws `APIError.signInNeeded`: the next person gets a new `Session`, so a request that was made
/// for Alice can never be sent with Bob's token.
public actor Session: AccessTokens {

  /// A token this close to its end might expire on the way to the server.
  static let margin: TimeInterval = 30

  /// Nil once the session has ended. Never set again after that.
  private var tokens: Tokens?
  private var refreshing: Task<Void, any Error>?
  private let store: any TokenStore
  private let server: SignInServer
  private let now: @Sendable () -> Date

  /// `tokens` must already be in the store.
  init(
    tokens: Tokens, store: any TokenStore, server: SignInServer,
    now: @escaping @Sendable () -> Date
  ) {
    self.tokens = tokens
    self.store = store
    self.server = server
    self.now = now
  }

  public func current() async throws -> String {
    guard let tokens else { throw APIError.signInNeeded }
    if tokens.accessTokenExpiry.timeIntervalSince(now()) > Self.margin {
      return tokens.accessToken
    }
    return try await refreshed()
  }

  public func replacement(for rejected: String) async throws -> String {
    guard let tokens else { throw APIError.signInNeeded }
    // Someone else has replaced it already.
    if tokens.accessToken != rejected { return tokens.accessToken }
    return try await refreshed()
  }

  /// Forgets the tokens, here and in the store. Returns the last refresh token, for ending the
  /// sign-in at Keycloak, or nil if this session had already ended. Then the store is left alone,
  /// because its tokens may belong to the next person.
  func end() -> String? {
    guard let last = tokens?.refreshToken else { return nil }
    tokens = nil
    // If this fails, `SignInModel` deletes them at the next start, before using any.
    try? store.delete()
    return last
  }

  /// Everyone who needs a new token waits for the same request. It runs in a task of its own, so
  /// a caller who gives up doesn't stop it for the others.
  private func refreshed() async throws -> String {
    let task = refreshing ?? Task { try await refresh() }
    refreshing = task
    let result = await task.result
    // The session may have ended during the wait. That matters more than how the refresh went.
    guard let tokens else { throw APIError.signInNeeded }
    try result.get()
    return tokens.accessToken
  }

  private func refresh() async throws {
    defer { refreshing = nil }
    guard let old = tokens else { return }
    guard !old.refreshTokenMayBeUsed else {
      _ = end()
      throw APIError.signInNeeded
    }

    var sent = old
    sent.refreshTokenMayBeUsed = true
    // Nothing was sent if this fails, and the next caller can try again.
    guard (try? store.save(sent)) != nil else { throw APIError.noAnswer }
    tokens = sent
    do {
      let new = try await server.tokens(forRefreshToken: old.refreshToken)
      // Signed out meanwhile: these tokens must not reach the store.
      guard tokens != nil else { return }
      // Saved before anyone uses them. If saving fails, the user can continue until the app closes.
      // The old tokens in the store are marked as used, so they do no harm.
      try? store.save(new)
      tokens = new
    } catch .notSent {
      if tokens != nil {
        tokens = old
        try? store.save(old)
      }
      throw APIError.noAnswer
    } catch .noAnswer {
      throw APIError.noAnswer
    } catch .invalidGrant {
      _ = end()
      throw APIError.signInNeeded
    } catch .unreadable(let status) {
      throw APIError.unreadable(status: status)
    }
  }
}
