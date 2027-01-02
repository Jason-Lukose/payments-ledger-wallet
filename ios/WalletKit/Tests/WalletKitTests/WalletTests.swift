import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")

/// Sign-in, payments and the account together, as the app connects them.
@MainActor
@Suite(.timeLimit(.minutes(1)))
struct WalletTests {
  let time = FakeTime()
  let keycloak = FakeKeycloak()
  let network = FakeConnectivity()
  let server: FakeServer
  let tokens = InMemoryTokenStore()
  let folder = Phone.newFolder()
  let store: WalletStore
  let defaults: FakeDefaults

  init() throws {
    server = FakeServer(time: time, people: [alice, bob])
    store = try WalletStore.open(in: folder)
    defaults = try #require(FakeDefaults(suiteName: nil))
    keycloak.signInAs(alice)
  }

  /// The app as it starts, with whatever is on the phone.
  private func start() async throws -> SignInModel {
    let now: @Sendable () -> Date = { Date(timeIntervalSince1970: 0) }
    let local = try #require(URL(string: "http://localhost:1"))
    let backend = FakeBackend(keycloak: keycloak, server: server)
    let model = SignInModel(
      server: SignInServer(issuer: local, transport: backend, now: now), apiURL: local,
      transport: backend, browser: FakeBrowser(), store: tokens, walletStore: store,
      limit: ApprovalLimit(defaults: .inMemory(), approver: FakeApprover()),
      connectivity: network, defaults: defaults, now: now)
    model.retryTiming = time.timing()
    await model.start()
    return model
  }

  private func signIn() async throws -> SignInModel {
    let model = try await start()
    await model.signIn()
    _ = try #require(model.wallet)
    return model
  }

  /// A payment to Bob whose first request never arrives.
  private func unfinishedPayment(_ model: SignInModel) async throws -> UUID {
    server.plan(.requestLost)
    let payment = PaymentDraft(.transfer(to: bob.person), amount: usd(5_00))
    try await model.wallet?.payments.confirm(payment)
    try await until("it waits to try again") { time.isSomeoneSleeping }
    return payment.id
  }

  private func cachedFiles() throws -> [String] {
    try FileManager.default.contentsOfDirectory(atPath: folder.path())
      .filter { $0.hasSuffix(".json") }
  }

  // MARK: - Starting

  /// The app must know whose payment it is before the API can be reached.
  @Test func afterAnOfflineRestartThePaymentContinues() async throws {
    let first = try await signIn()
    await first.wallet?.account.refresh()
    let payment = try await unfinishedPayment(first)
    await first.wallet?.payments.stop()

    keycloak.fail("me", .unreachable(.notConnectedToInternet))
    server.setDown(true)
    let restarted = try await start()
    #expect(restarted.message == .noConnection)
    let wallet = try #require(restarted.wallet)
    #expect(wallet.account.snapshot != nil)
    #expect(wallet.payments.current?.id == payment)

    try await until("it waits to try again") { time.isSomeoneSleeping }
    server.setDown(false)
    await restarted.cameToForeground()
    try await until("it is finished") { wallet.payments.current?.isFinished == true }
    #expect(server.movements.map(\.key) == [payment.uuidString])
  }

  @Test func whenTheNetworkReturnsPaymentsArePossibleAgain() async throws {
    let wallet = try #require(try await signIn().wallet)
    network.set(online: false)
    server.setDown(true)
    await wallet.account.refresh()
    #expect(wallet.obstacle == .offline)

    server.setDown(false)
    network.set(online: true)
    try await until("the account was read again") { wallet.obstacle == nil }
  }

  @Test func aRefreshKeepsTheProfile() async throws {
    let model = try await signIn()
    keycloak.expireAccessTokens()
    // Not `loadProfile()`: that would save the profile again.
    await model.wallet?.account.refresh()
    #expect(tokens.load()?.refreshToken == "refresh-2")
    #expect(tokens.load()?.profile?.accountId == alice.account)
  }

  /// The app was killed after sign-out began, but before everything was deleted.
  @Test func aSignOutThatWasInterruptedIsCompletedAtTheNextStart() async throws {
    let model = try await signIn()
    await model.wallet?.account.refresh()
    #expect(try cachedFiles().count == 1)
    defaults.set(false, forKey: "signedIn")

    let restarted = try await start()
    #expect(restarted.wallet == nil)
    #expect(tokens.load() == nil)
    #expect(try cachedFiles().isEmpty)
  }

  // MARK: - Signing out

  @Test func signingOutDeletesEverythingButTheUnfinishedPayment() async throws {
    let model = try await signIn()
    await model.wallet?.account.refresh()
    let payment = try await unfinishedPayment(model)
    let old = try #require(model.wallet)
    await old.activity.update()
    #expect(!old.activity.items.isEmpty)
    await model.signOut()

    #expect(model.wallet == nil)
    #expect(model.profile == nil)
    #expect(tokens.load() == nil)
    #expect(try cachedFiles().isEmpty)
    #expect(old.payments.current == nil)
    #expect(old.account.snapshot == nil)
    #expect(old.activity.items.isEmpty)
    #expect(try await store.payment(of: alice.account)?.id == payment)
  }

  /// A refresh can take 30 seconds on a bad network, and the payment waits for it.
  @Test func signingOutDoesNotWaitForARefresh() async throws {
    let model = try await signIn()
    keycloak.expireAccessTokens()
    let gate = keycloak.hold("token")
    defer { gate.open() }
    let payment = PaymentDraft(.transfer(to: bob.person), amount: usd(5_00))
    try await model.wallet?.payments.confirm(payment)
    await gate.arrival()

    let signingOut = Task { await model.signOut() }
    try await until("it is signed out") {
      if case .signedOut = model.state { true } else { false }
    }
    await signingOut.value
    #expect(model.wallet == nil)
    #expect(try await store.payment(of: alice.account)?.isFinished == false)
    #expect(server.movements.isEmpty)
  }

  @Test func alicesPaymentWaitsWhileBobIsSignedIn() async throws {
    let model = try await signIn()
    let payment = try await unfinishedPayment(model)
    await model.signOut()

    keycloak.signInAs(bob)
    await model.signIn()
    #expect(model.profile?.accountId == bob.account)
    #expect(model.wallet?.payments.current == nil)
    await model.cameToForeground()
    #expect(server.movements.isEmpty)
    await model.signOut()

    keycloak.signInAs(alice)
    await model.signIn()
    try await until("it is finished") { model.wallet?.payments.current?.isFinished == true }
    #expect(server.movements.map(\.key) == [payment.uuidString])
    #expect(server.movements.map(\.user) == [alice.account])
  }

  /// No screen has to notice it: the payment itself finds out.
  @Test func anExpiredSignInClosesTheWallet() async throws {
    let model = try await signIn()
    await model.wallet?.account.refresh()
    keycloak.expireAccessTokens()
    keycloak.endAllSessions()
    let payment = PaymentDraft(.transfer(to: bob.person), amount: usd(5_00))
    try await model.wallet?.payments.confirm(payment)

    try await until("it is signed out") {
      if case .signedOut = model.state { true } else { false }
    }
    #expect(model.message == .signInExpired)
    #expect(model.wallet == nil)
    #expect(try cachedFiles().isEmpty)
    #expect(try await store.payment(of: alice.account)?.id == payment.id)
  }
}

/// Sends sign-in requests to the one fake and everything else to the other, as the person whose
/// token it carries.
private struct FakeBackend: Transport {
  let keycloak: FakeKeycloak
  let server: FakeServer

  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    if ["token", "logout", "me"].contains(request.url?.lastPathComponent) {
      return try await keycloak.send(request)
    }
    var request = request
    let token = request.value(forHTTPHeaderField: "Authorization")?.dropFirst("Bearer ".count)
    let user = keycloak.user(of: String(token ?? ""))
    request.setValue(
      "Bearer \(user?.account.uuidString ?? "")", forHTTPHeaderField: "Authorization")
    return try await server.send(request)
  }
}
