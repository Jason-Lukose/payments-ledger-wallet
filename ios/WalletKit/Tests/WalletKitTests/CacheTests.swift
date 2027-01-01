import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")

@MainActor
struct CacheTests {
  let phone: Phone
  let today = Date(timeIntervalSince1970: 1_800_000_000)

  init() throws { phone = try Phone(alice, others: [bob]) }

  private func account(_ user: User, on date: Date? = nil) throws -> Account {
    let date = date ?? today
    return Account(
      owner: user.account, api: try Phone.api(phone.server, FakeSignIn(user)),
      store: phone.storage.store, now: { date })
  }

  @Test func offlineShowsOldDataAndItsTime() async throws {
    try await account(alice).refresh()

    // A day later, without a network.
    let tomorrow = today + 86_400
    phone.server.setDown(true)
    let later = try account(alice, on: tomorrow)
    await later.load()
    #expect(later.snapshot?.balance.available == usd(1_000_000))
    #expect(later.snapshot?.activity.items.count == 1)
    #expect(later.snapshot?.readAt == today)

    await later.refresh()
    #expect(later.problem == .noAnswer)
    #expect(later.snapshot?.readAt == today)

    phone.server.setDown(false)
    await later.refresh()
    #expect(later.problem == nil)
    #expect(later.snapshot?.readAt == tomorrow)
  }

  @Test func anotherUserNeverSeesIt() async throws {
    try await account(alice).refresh()
    phone.server.setDown(true)
    let his = try account(bob)
    await his.load()
    #expect(his.snapshot == nil)
    await his.refresh()
    #expect(his.snapshot == nil)
  }

  @Test func signingOutDeletesOnlyThatPersonsCache() async throws {
    phone.server.plan(.requestLost)
    let unfinished = try await phone.send(1, to: bob.person)
    let hers = try account(alice)
    let his = try account(bob)
    await hers.refresh()
    await his.refresh()

    try await hers.deleteCache()
    #expect(hers.snapshot == nil)
    let store = phone.storage.store
    #expect(await store.snapshot(of: alice.account) == nil)
    #expect(await store.snapshot(of: bob.account) != nil)
    #expect(try await store.payment(of: alice.account)?.id == unfinished.id)

    // Whatever a screen still asks for is not saved again.
    await hers.refresh()
    #expect(hers.snapshot == nil)
    #expect(await store.snapshot(of: alice.account) == nil)
  }

  /// Not even a file that only a tool could read.
  @Test func signingOutLeavesNoTraceOfTheCache() async throws {
    let folder = try #require(phone.folder)
    func filesWithCache() throws -> [String] {
      try FileManager.default.contentsOfDirectory(atPath: folder.path()).filter {
        try Data(contentsOf: folder.appending(path: $0)).contains(Data("readAt".utf8))
      }
    }
    let hers = try account(alice)
    await hers.refresh()
    #expect(try filesWithCache().count == 1)

    try await hers.deleteCache()
    #expect(try filesWithCache().isEmpty)
    // Signing out twice, or without a cache, is fine.
    try await hers.deleteCache()
  }

  @Test func signingOutKeepsOnlyResultsThatActivityDoesNotShow() async throws {
    let store = phone.storage.store
    try await phone.send(1, to: bob.person)
    try await store.deleteCache(of: alice.account)
    #expect(try await store.payment(of: alice.account) == nil)

    try await phone.send(1, to: Person(username: "nobody", displayName: "Nobody"))
    try await store.deleteCache(of: alice.account)
    #expect(try await store.payment(of: alice.account)?.isFinished == true)
  }

  @Test func noNewPaymentsOffline() async throws {
    phone.network.set(online: false)
    await #expect(throws: PaymentNotStarted.offline) {
      try await phone.payments.confirm(PaymentDraft(.deposit, amount: usd(1)))
    }
    #expect(try await phone.storage.payment(of: alice.account) == nil)
  }

  /// Being offline is only a hint. It never ends a payment.
  @Test func anUnfinishedPaymentStaysUnfinishedOffline() async throws {
    phone.server.chooseFaults { .answerLost }
    try await phone.send(1, to: bob.person)
    phone.network.set(online: false)
    try await phone.wait(.seconds(1_200))
    #expect(phone.state == .checking)
  }

  @Test func onlyChangesOfTheNetworkAreReported() async {
    let network = NetworkConnectivity()
    let changes = network.changes()
    // It starts online, so the first change can only be to offline, whatever this machine's real
    // network does in the meantime.
    network.update(isOnline: true)
    network.update(isOnline: false)
    var iterator = changes.makeAsyncIterator()
    #expect(await iterator.next() == false)
  }
}
