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
  private let whenExpired: @Sendable (Session) async -> Void

  /// `tokens` must already be in the store. `whenExpired` is called if Keycloak ends the sign-in.
  init(
    tokens: Tokens, store: any TokenStore, server: SignInServer,
    now: @escaping @Sendable () -> Date,
    whenExpired: @escaping @Sendable (Session) async -> Void = { _ in }
  ) {
    self.tokens = tokens
    self.store = store
    self.server = server
    self.now = now
    self.whenExpired = whenExpired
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
    // Nobody can use its result any more, and sign-out shouldn't wait for a slow network.
    refreshing?.cancel()
    // If this fails, `SignInModel` deletes them at the next start, before using any.
    try? store.delete()
    return last
  }

  /// Saves who signed in, next to the tokens.
  func remember(_ profile: Profile) {
    guard var tokens, tokens.profile != profile else { return }
    tokens.profile = profile
    self.tokens = tokens
    // If this fails, the app needs a network after the next start to know who it is.
    try? store.save(tokens)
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

  /// After a lost or unreadable answer the session keeps its refresh token and sends it again when
  /// a token is next needed. If the first request never arrived, that works. If it did, the token is
  /// used up: Keycloak says `invalid_grant`, and the person signs in again. Giving up at once would
  /// ask for that every time.
  private func refresh() async throws {
    defer { refreshing = nil }
    guard let old = tokens else { return }
    do {
      var new = try await server.tokens(forRefreshToken: old.refreshToken)
      // Signed out meanwhile: these tokens must not reach the store.
      guard let tokens else { return }
      new.profile = tokens.profile
      // Saved before anyone uses them. If saving fails, the user can continue until the app closes.
      try? store.save(new)
      self.tokens = new
    } catch .noAnswer {
      throw APIError.noAnswer
    } catch .invalidGrant {
      _ = end()
      // Not awaited: it waits for payments to stop, and they may be waiting for this refresh.
      Task { await whenExpired(self) }
      throw APIError.signInNeeded
    } catch .unreadable(let status) {
      throw APIError.unreadable(status: status)
    }
  }
}
