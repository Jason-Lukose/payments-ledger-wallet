import Foundation
import Testing

@testable import WalletKit

/// M-12: many requests that fail together cause one refresh.
@Suite(.timeLimit(.minutes(1)))
struct SessionTests {
  let clock = FakeClock()
  let keycloak: FakeKeycloak
  let server: SignInServer
  let store: InMemoryTokenStore
  let session: Session

  init() throws {
    keycloak = FakeKeycloak(now: clock.now)
    server = SignInServer(
      issuer: try #require(URL(string: "http://localhost:1/realms/ledger")), transport: keycloak,
      now: clock.now)
    let tokens = keycloak.issueTokens()
    store = InMemoryTokenStore(tokens)
    session = Session(tokens: tokens, store: store, server: server, now: clock.now)
  }

  private var refreshes: Int { keycloak.requests(to: "token").count }

  /// Starts callers that are all waiting for the actor or the refresh when this returns: an
  /// immediate task runs until its first wait, and the actor takes calls in order.
  private func callers(_ count: Int, rejected: String = "access-1") async -> [Task<
    String, any Error
  >] {
    let tasks = (0..<count).map { _ in
      Task.immediate { try await session.replacement(for: rejected) }
    }
    _ = try? await session.current()
    return tasks
  }

  // MARK: - One refresh

  @Test func twentyRefusedRequestsCauseOneRefresh() async throws {
    let api = WalletAPI(
      baseURL: try #require(URL(string: "http://localhost:1")), transport: keycloak,
      tokens: session)
    keycloak.expireAccessTokens()

    try await withThrowingTaskGroup { group in
      for _ in 0..<20 {
        group.addTask { try await api.me() }
      }
      try await group.waitForAll()
    }

    #expect(refreshes == 1)
  }

  @Test func everyoneWaitsForTheSameRefresh() async throws {
    let gate = keycloak.hold("token")
    let callers = await callers(20)
    await gate.arrival()
    #expect(refreshes == 1)
    gate.open()

    for caller in callers {
      #expect(try await caller.value == "access-2")
    }
    #expect(refreshes == 1)
    #expect(store.load()?.refreshToken == "refresh-2")
  }

  @Test func aLateCallerGetsTheNewTokenWithoutARequest() async throws {
    #expect(try await session.replacement(for: "access-1") == "access-2")
    #expect(try await session.replacement(for: "access-1") == "access-2")
    #expect(refreshes == 1)
    // But the new one can be refused too.
    #expect(try await session.replacement(for: "access-2") == "access-3")
  }

  @Test func refreshesShortlyBeforeTheTokenExpires() async throws {
    clock.advance(seconds: 269)
    #expect(try await session.current() == "access-1")
    #expect(refreshes == 0)

    clock.advance(seconds: 1)
    #expect(try await session.current() == "access-2")
    #expect(try await session.current() == "access-2")
    #expect(refreshes == 1)
  }

  @Test func aCallerWhoGivesUpDoesNotStopTheOthers() async throws {
    let gate = keycloak.hold("token")
    let callers = await callers(2)
    await gate.arrival()
    // The first one started the refresh.
    callers[0].cancel()
    gate.open()

    #expect(try await callers[1].value == "access-2")
    #expect(refreshes == 1)
  }

  // MARK: - Failures

  /// The request never arrived, so the refresh token is still good.
  @Test(arguments: [URLError.Code.notConnectedToInternet, .timedOut, .networkConnectionLost])
  func aRefreshThatNeverArrivedIsRepeated(code: URLError.Code) async throws {
    keycloak.fail("token", .unreachable(code))
    await #expect(throws: APIError.noAnswer) { try await session.replacement(for: "access-1") }
    #expect(store.load()?.refreshToken == "refresh-1")

    #expect(try await session.replacement(for: "access-1") == "access-2")
    #expect(store.load()?.refreshToken == "refresh-2")
  }

  /// Keycloak did refresh, so "refresh-1" is used up. Only asking again can show that.
  @Test(arguments: [URLError.Code.timedOut, .networkConnectionLost])
  func aRefreshWhoseAnswerWasLostEndsInSignIn(code: URLError.Code) async throws {
    keycloak.fail("token", .lostAnswer(code))
    await #expect(throws: APIError.noAnswer) { try await session.replacement(for: "access-1") }
    // Still signed in for as long as the access token lasts.
    #expect(try await session.current() == "access-1")

    await #expect(throws: APIError.signInNeeded) {
      try await session.replacement(for: "access-1")
    }
    #expect(refreshes == 2)
    #expect(store.load() == nil)
  }

  @Test func anAppKilledDuringARefreshTriesTheSavedTokenAgain() async throws {
    keycloak.fail("token", .unreachable(.networkConnectionLost))
    _ = try? await session.replacement(for: "access-1")
    let saved = try #require(store.load())
    let restarted = Session(tokens: saved, store: store, server: server, now: clock.now)
    #expect(try await restarted.replacement(for: "access-1") == "access-2")
  }

  @Test func aRefusedRefreshAsksForSignIn() async throws {
    keycloak.endAllSessions()
    await #expect(throws: APIError.signInNeeded) {
      try await session.replacement(for: "access-1")
    }
    #expect(store.load() == nil)
    await #expect(throws: APIError.signInNeeded) { try await session.current() }
    #expect(refreshes == 1)
  }

  @Test(arguments: [
    (503, ""), (200, "<html>Welcome</html>"), (400, #"{"error": "invalid_request"}"#),
    (200, #"{"access_token": "", "refresh_token": "r", "expires_in": 300}"#),
  ])
  func anUnreadableAnswerDoesNotSignOut(status: Int, body: String) async throws {
    keycloak.fail("token", .answer(status, body))
    await #expect(throws: APIError.unreadable(status: status)) {
      try await session.replacement(for: "access-1")
    }
    #expect(try await session.current() == "access-1")
    // The next attempt works.
    #expect(try await session.replacement(for: "access-1") == "access-2")
  }

  // MARK: - After the end

  @Test func aRefreshThatFinishesAfterSignOutChangesNothing() async throws {
    // Its answer was already here when the request was cancelled.
    let gate = keycloak.hold("token", evenIfCancelled: true)
    let callers = await callers(3)
    await gate.arrival()

    #expect(await session.end() == "refresh-1")
    let bob = Tokens(accessToken: "bob", accessTokenExpiry: .distantFuture, refreshToken: "bob")
    store.save(bob)
    gate.open()

    for caller in callers {
      await #expect(throws: APIError.signInNeeded) { try await caller.value }
    }
    #expect(store.load() == bob)
  }

  @Test func anOldSessionNeverWorksAgain() async throws {
    #expect(await session.end() == "refresh-1")
    #expect(store.load() == nil)
    let bob = Tokens(accessToken: "bob", accessTokenExpiry: .distantFuture, refreshToken: "bob")
    store.save(bob)

    await #expect(throws: APIError.signInNeeded) { try await session.current() }
    await #expect(throws: APIError.signInNeeded) {
      try await session.replacement(for: "access-1")
    }
    // Ending it twice must not delete Bob's tokens.
    #expect(await session.end() == nil)
    #expect(store.load() == bob)
    #expect(refreshes == 0)
  }
}
