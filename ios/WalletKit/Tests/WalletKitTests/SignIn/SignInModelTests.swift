import Foundation
import Testing

@testable import WalletKit

@MainActor
@Suite(.timeLimit(.minutes(1)))
struct SignInModelTests {
  let keycloak = FakeKeycloak()
  let store = InMemoryTokenStore()
  let defaults: FakeDefaults

  init() throws {
    defaults = try #require(FakeDefaults(suiteName: nil))
  }

  private func model(
    browser: FakeBrowser = FakeBrowser(), store: (any TokenStore)? = nil
  ) throws -> SignInModel {
    let issuer = try #require(URL(string: "http://localhost:1/realms/ledger"))
    let now: @Sendable () -> Date = { Date(timeIntervalSince1970: 0) }
    return SignInModel(
      server: SignInServer(issuer: issuer, transport: keycloak, now: now),
      apiURL: try #require(URL(string: "http://localhost:1")), transport: keycloak,
      browser: browser, store: store ?? self.store,
      walletStore: try WalletStore.open(in: Phone.newFolder()),
      limit: ApprovalLimit(defaults: .inMemory(), approver: FakeApprover()),
      connectivity: FakeConnectivity(), defaults: defaults, now: now)
  }

  private func signedInModel() async throws -> SignInModel {
    let model = try model()
    await model.start()
    await model.signIn()
    #expect(model.profile?.displayName == "Alice Example")
    return model
  }

  // MARK: - Signing in

  @Test func signingInShowsTheName() async throws {
    let model = try await signedInModel()
    #expect(model.signedIn != nil)
    #expect(model.message == nil)
    #expect(store.load()?.refreshToken == "refresh-1")
  }

  @Test func cancellingIsNotAnError() async throws {
    let model = try model(browser: FakeBrowser { _ in throw SignInError.cancelled })
    await model.start()
    await model.signIn()
    #expect(model.isSignedOut)
    #expect(model.message == nil)
  }

  @Test func failuresAreExplained() async throws {
    let model = try model()
    await model.start()
    keycloak.fail("token", .unreachable(.notConnectedToInternet))
    await model.signIn()
    #expect(model.message == .noConnection)

    keycloak.fail("token", .answer(500, ""))
    await model.signIn()
    #expect(model.message == .signInFailed)
    #expect(model.isSignedOut)
    #expect(store.load() == nil)
  }

  @Test func aSignInThatCannotBeSavedIsEnded() async throws {
    let model = try model(store: BrokenStore(canSave: false))
    await model.start()
    await model.signIn()
    #expect(model.isSignedOut)
    #expect(model.message == .signInFailed)
    #expect(keycloak.requests(to: "logout").count == 1)
  }

  // MARK: - Starting

  @Test func aRestartStaysSignedIn() async throws {
    _ = try await signedInModel()
    let restarted = try model()
    await restarted.start()
    #expect(restarted.profile?.displayName == "Alice Example")
    #expect(keycloak.requests(to: "token").count == 1)
  }

  @Test func offlineARestartStaysSignedInAndCanTryAgain() async throws {
    _ = try await signedInModel()
    let restarted = try model()
    keycloak.fail("me", .unreachable(.notConnectedToInternet))
    await restarted.start()
    #expect(restarted.signedIn != nil)
    #expect(restarted.profile?.displayName == "Alice Example")
    #expect(restarted.message == .noConnection)

    await restarted.loadProfile()
    #expect(restarted.message == nil)
  }

  @Test func afterAReinstallOldTokensAreDeleted() async throws {
    _ = try await signedInModel()
    // Reinstalling removes the settings but not the Keychain.
    defaults.set(false, forKey: "signedIn")
    let reinstalled = try model()
    await reinstalled.start()
    #expect(reinstalled.isSignedOut)
    #expect(store.load() == nil)
  }

  // MARK: - Signing out

  @Test func signingOutForgetsTheTokensBeforeTellingKeycloak() async throws {
    let model = try await signedInModel()
    let gate = keycloak.hold("logout")
    let signingOut = Task { await model.signOut() }
    await gate.arrival()
    // Keycloak hasn't answered yet, and may never do.
    #expect(store.load() == nil)
    #expect(model.isSignedOut)
    #expect(model.profile == nil)
    gate.open()
    await signingOut.value

    let sent = try #require(keycloak.requests(to: "logout").first)
    #expect(sent.form == ["client_id": "ledger-wallet", "refresh_token": "refresh-1"])
  }

  @Test func signingOutWorksOffline() async throws {
    let model = try await signedInModel()
    keycloak.fail("logout", .unreachable(.notConnectedToInternet))
    await model.signOut()
    #expect(model.isSignedOut)
    #expect(model.message == nil)
    #expect(store.load() == nil)
  }

  @Test func tokensThatCannotBeDeletedAreNotUsedAgain() async throws {
    let broken = BrokenStore(canDelete: false)
    let model = try model(store: broken)
    await model.start()
    await model.signIn()
    await model.signOut()
    #expect(try broken.load() != nil)

    let restarted = try self.model(store: broken)
    await restarted.start()
    #expect(restarted.isSignedOut)
  }

  @Test func anExpiredSignInSaysSo() async throws {
    let model = try await signedInModel()
    keycloak.expireAccessTokens()
    keycloak.endAllSessions()
    await model.loadProfile()
    try await until("it is signed out") { model.isSignedOut }
    #expect(model.message == .signInExpired)
    #expect(store.load() == nil)
  }

  // MARK: - The next person

  @Test func theOldClientNeverWorksForTheNextPerson() async throws {
    let model = try await signedInModel()
    let old = try #require(model.signedIn)
    await model.signOut()
    await model.signIn()
    let requests = keycloak.requests(to: "me").count

    await #expect(throws: APIError.signInNeeded) { try await old.api.me() }
    #expect(keycloak.requests(to: "me").count == requests)

    // Its late error doesn't sign out the next person either.
    await model.signInExpired(old)
    #expect(model.signedIn != nil)
    #expect(store.load()?.refreshToken == "refresh-2")
  }

  @Test func aLateAnswerDoesNotShowTheLastPersonsName() async throws {
    let model = try await signedInModel()
    let gate = keycloak.hold("me")
    let loading = Task { await model.loadProfile() }
    await gate.arrival()
    await model.signOut()
    gate.open()
    await loading.value
    #expect(model.profile == nil)
    #expect(model.isSignedOut)
  }
}

extension SignInModel {
  fileprivate var signedIn: SignedIn? {
    if case .signedIn(let signedIn) = state { signedIn } else { nil }
  }
  fileprivate var isSignedOut: Bool {
    if case .signedOut = state { true } else { false }
  }
}

/// A Keychain that refuses to save or to delete.
private struct BrokenStore: TokenStore {
  var canSave = true
  var canDelete = true
  private let working = InMemoryTokenStore()

  init(canSave: Bool = true, canDelete: Bool = true) {
    self.canSave = canSave
    self.canDelete = canDelete
  }

  func load() throws -> Tokens? { working.load() }
  func save(_ tokens: Tokens) throws {
    guard canSave else { throw KeychainError(status: errSecNotAvailable) }
    working.save(tokens)
  }
  func delete() throws {
    guard canDelete else { throw KeychainError(status: errSecNotAvailable) }
    working.delete()
  }
}
