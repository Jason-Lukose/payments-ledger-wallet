import Foundation
import Synchronization
import Testing

@testable import WalletKit

/// A phone with the app on it: what is on its disk survives, and the app can be killed and reopened.
@MainActor
final class Phone {
  let time = FakeTime()
  let server: FakeServer
  let network = FakeConnectivity()
  let approver = FakeApprover()
  let limit: ApprovalLimit
  let storage: BreakableStorage
  let folder: URL?
  var random: @Sendable (ClosedRange<Int>) -> Int = { $0.upperBound }

  private(set) var payments: Payments
  private(set) var user: User
  private(set) var signIn: FakeSignIn

  /// With a `store`, several phones share one file, which is faster.
  init(_ user: User, others: [User] = [], store: WalletStore? = nil) throws {
    self.user = user
    server = FakeServer(time: time, people: [user] + others)
    let folder = store == nil ? Self.newFolder() : nil
    self.folder = folder
    storage = BreakableStorage(try store ?? WalletStore.open(in: folder ?? Self.newFolder()))
    limit = ApprovalLimit(defaults: .inMemory(), approver: approver)
    signIn = FakeSignIn(user)
    payments = try Self.payments(
      user, signIn, server, storage, limit, approver, network, time.timing())
  }

  nonisolated static func newFolder() -> URL {
    URL.temporaryDirectory.appending(path: "WalletKitTests/\(UUID())")
  }

  private static func payments(
    _ user: User, _ signIn: FakeSignIn, _ server: FakeServer, _ storage: BreakableStorage,
    _ limit: ApprovalLimit, _ approver: FakeApprover, _ network: FakeConnectivity,
    _ timing: RetryTiming
  ) throws -> Payments {
    Payments(
      owner: user.account, api: try api(server, signIn), storage: storage, limit: limit,
      approver: approver, connectivity: network, timing: timing)
  }

  static func api(_ server: FakeServer, _ signIn: FakeSignIn) throws -> WalletAPI {
    WalletAPI(
      baseURL: try #require(URL(string: "http://localhost:1")), transport: server, tokens: signIn)
  }

  // MARK: - What a person does

  /// Confirms a payment and waits until the app has nothing to do but wait.
  @discardableResult
  func send(_ cents: Int64, to person: Person) async throws -> PaymentDraft {
    let draft = PaymentDraft(.transfer(to: person), amount: usd(cents))
    try await payments.confirm(draft)
    try await untilQuiet()
    return draft
  }

  /// The app is gone at once. A request that was on its way loses its answer, and nothing more is
  /// written. Then a new instance starts with the same disk.
  func killAndReopen(as next: User? = nil) async throws {
    await payments.stop()
    storage.breakSaving(false)
    if let next, next != user {
      user = next
      signIn = FakeSignIn(next)
    }
    payments = try Self.payments(
      user, signIn, server, storage, limit, approver, network, time.timing(random: random))
    try await payments.start()
    try await untilQuiet()
  }

  func signOut() async {
    await payments.stop()
    signIn.end()
  }

  func signIn(as next: User) async throws {
    await signOut()
    user = next
    signIn = FakeSignIn(next)
    try await killAndReopen()
  }

  /// Lets time pass, and everything that is due happen in order.
  func wait(_ length: Duration) async throws {
    let end = time.now + length
    while true {
      let next = min(time.nextEnd ?? end, server.nextLate ?? end, end)
      server.runLate(until: next)
      time.move(to: next)
      try await untilQuiet()
      if next >= end { return }
    }
  }

  // MARK: - Waiting

  /// Until the app sleeps, waits for an answer, or is finished.
  func untilQuiet() async throws {
    try await until("the app is quiet") {
      self.time.isSomeoneSleeping || self.server.isSomeoneWaiting
        || self.payments.current?.isFinished ?? true
    }
  }

  var state: Payment.State? { payments.current?.state }
}

/// Looks again and again, without sleeping, and gives up after a while instead of hanging.
@MainActor
func until(_ what: Comment, _ condition: () -> Bool) async throws {
  let clock = ContinuousClock()
  let start = clock.now
  while !condition() {
    try #require(start.duration(to: clock.now) < .seconds(10), "Waited too long until \(what)")
    await Task.yield()
  }
}

func usd(_ cents: Int64) -> Money { Money(minorUnits: cents, currency: "USD") }

extension UserDefaults {
  /// Settings that never reach the disk.
  static func inMemory() -> UserDefaults { InMemoryDefaults() }
}

private final class InMemoryDefaults: UserDefaults {
  private let values = Mutex<[String: Data]>([:])

  override func data(forKey name: String) -> Data? { values.withLock { $0[name] } }
  override func set(_ value: Any?, forKey name: String) {
    let data = value as? Data
    values.withLock { $0[name] = data }
  }
}

final class FakeConnectivity: Connectivity {
  private struct State {
    var isOnline = true
    var listeners: [AsyncStream<Bool>.Continuation] = []
  }
  private let state = Mutex(State())

  var isOnline: Bool { state.withLock { $0.isOnline } }

  func changes() -> AsyncStream<Bool> {
    let (stream, continuation) = AsyncStream.makeStream(of: Bool.self)
    state.withLock { $0.listeners.append(continuation) }
    return stream
  }

  func set(online: Bool) {
    state.withLock { state in
      state.isOnline = online
      state.listeners.forEach { $0.yield(online) }
    }
  }
}

/// Answers as planned, and remembers what it was asked.
final class FakeApprover: Approver {
  private struct State {
    var result = ApprovalResult.approved
    var reasons: [String] = []
    var action: (@Sendable () async -> Void)?
  }
  private let state = Mutex(State())

  var reasons: [String] { state.withLock { $0.reasons } }
  func answer(_ result: ApprovalResult) { state.withLock { $0.result = result } }
  /// Happens while the question is on the screen.
  func meanwhile(_ action: @escaping @Sendable () async -> Void) {
    state.withLock { $0.action = action }
  }

  func approve(reason: String) async -> ApprovalResult {
    let action = state.withLock { state in
      state.reasons.append(reason)
      return state.action
    }
    await action?()
    return state.withLock { $0.result }
  }
}

/// The real store, except that saving can fail.
final class BreakableStorage: PaymentStorage {
  let store: WalletStore
  private let isBroken = Mutex(false)
  private let finished = Mutex<[UUID: [PaymentOutcome]]>([:])

  private let whenSaving = Mutex<(@Sendable () async -> Void)?>(nil)

  init(_ store: WalletStore) { self.store = store }

  /// Happens just before a new payment is saved.
  func beforeAdding(_ action: @escaping @Sendable () async -> Void) {
    whenSaving.withLock { $0 = action }
  }

  /// Every result that was saved, also of payments that are gone since.
  var outcomes: [UUID: [PaymentOutcome]] { finished.withLock { $0 } }

  func breakSaving(_ broken: Bool = true) { isBroken.withLock { $0 = broken } }

  private func check() throws(StorageProblem) {
    if isBroken.withLock({ $0 }) { throw .failed }
  }

  func payment(of owner: UUID) async throws(StorageProblem) -> Payment? {
    try await store.payment(of: owner)
  }
  func add(_ payment: Payment) async throws(StorageProblem) -> Bool {
    try check()
    let action = whenSaving.withLock { $0 }
    await action?()
    return try await store.add(payment)
  }
  func finish(_ id: UUID, _ outcome: PaymentOutcome) async throws(StorageProblem) {
    try check()
    try await store.finish(id, outcome)
    finished.withLock { $0[id, default: []].append(outcome) }
  }
  func removeFinished(_ id: UUID) async throws(StorageProblem) {
    try check()
    try await store.removeFinished(id)
  }
}
