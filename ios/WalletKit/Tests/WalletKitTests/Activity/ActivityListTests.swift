import Foundation
import Synchronization
import Testing

@testable import WalletKit

private let alice = User(username: "alice")

@MainActor
@Suite(.timeLimit(.minutes(1)))
struct ActivityListTests {
  typealias Entry = ActivityServer.Entry

  /// The time on this phone. Moves one second each time someone looks.
  private final class Clock: Sendable {
    private let seconds = Mutex(0)
    @Sendable func now() -> Date {
      seconds.withLock {
        $0 += 1
        return Date(timeIntervalSince1970: TimeInterval($0))
      }
    }
  }

  private let clock = Clock()

  private func make(_ server: ActivityServer) throws -> (list: ActivityList, account: Account) {
    let api = try api(server)
    let account = Account(
      owner: alice.account, api: api, store: try WalletStore.open(in: Phone.newFolder()),
      now: clock.now)
    return (
      ActivityList(owner: alice.account, api: api, account: account, now: clock.now), account
    )
  }

  private func api(_ server: ActivityServer) throws -> WalletAPI {
    WalletAPI(
      baseURL: try #require(URL(string: "http://localhost:1")), transport: server,
      tokens: FakeSignIn(alice))
  }

  private func transfers(_ count: Int) -> [Entry] { (0..<count).map { _ in Entry() } }

  // MARK: - Pages

  @Test func loadsPageByPageToTheEnd() async throws {
    let server = ActivityServer(transfers(70))
    let (list, _) = try make(server)
    await list.update()
    #expect(list.items.count == 30)
    #expect(list.hasOlder)
    await list.loadOlder()
    await list.loadOlder()
    #expect(list.items.map(\.id) == server.entries.map(\.id))
    #expect(!list.hasOlder)
    await list.loadOlder()
    #expect(server.requests.count == 3)
    #expect(server.requests.allSatisfy { $0.limit == 30 && $0.types.isEmpty })
  }

  @Test func manyRequestsForTheNextPageBecomeOne() async throws {
    let server = ActivityServer(transfers(100))
    let (list, _) = try make(server)
    await list.update()
    server.hold()
    let asking = (0..<5).map { _ in Task { await list.loadOlder() } }
    try await until("a request waits") { server.heldCount == 1 }
    for _ in 0..<50 { await Task.yield() }
    server.release()
    for task in asking { await task.value }
    #expect(server.requests.count == 2)
    #expect(server.mostOpen == 1)
    #expect(list.items.count == 60)
  }

  /// Scrolling on must not cancel the page that a row asked for.
  @Test func aRowThatIsGoneStillGetsItsPage() async throws {
    let server = ActivityServer(transfers(60))
    let (list, _) = try make(server)
    await list.update()
    server.hold()
    let row = Task { await list.loadOlder() }
    try await until("a request waits") { server.heldCount == 1 }
    row.cancel()
    server.release()
    await row.value
    #expect(list.items.count == 60)
  }

  @Test func neverShowsAnEntryTwice() async throws {
    let server = ActivityServer(transfers(50))
    server.repeatLastEntries()
    let (list, _) = try make(server)
    await list.update()
    await list.loadOlder()
    #expect(list.items.map(\.id) == server.entries.map(\.id))
  }

  @Test func anErrorFurtherDownKeepsTheListAndCanBeRetried() async throws {
    let server = ActivityServer(transfers(40))
    let (list, _) = try make(server)
    await list.update()
    server.setDown(true)
    await list.loadOlder()
    #expect(list.items.count == 30)
    #expect(list.olderProblem == .noAnswer)
    #expect(list.problem == nil)
    #expect(list.loading == nil)

    server.setDown(false)
    await list.loadOlder()
    #expect(list.olderProblem == nil)
    #expect(list.items.map(\.id) == server.entries.map(\.id))
  }

  // MARK: - Starting again

  @Test func reloadStartsFromTheNewestAndKeepsTheListMeanwhile() async throws {
    let server = ActivityServer(transfers(40))
    let (list, _) = try make(server)
    await list.update()
    await list.loadOlder()
    server.arrive(Entry(type: .deposit))

    server.hold()
    let reloading = Task { await list.reload() }
    try await until("a request waits") { server.heldCount == 1 }
    #expect(list.items.count == 40)
    server.release()
    await reloading.value
    #expect(list.items.map(\.id) == server.entries.prefix(30).map(\.id))
  }

  @Test func aReloadReplacesAPageThatIsStillLoading() async throws {
    let server = ActivityServer(transfers(70))
    let (list, _) = try make(server)
    await list.update()
    server.hold()
    let older = Task { await list.loadOlder() }
    try await until("a request waits") { server.heldCount == 1 }
    let reloading = Task { await list.reload() }
    try await until("both wait") { server.heldCount == 2 }
    server.releaseFirst()
    await older.value
    #expect(list.items.count == 30)
    #expect(list.loading == .newest)
    server.release()
    await reloading.value
    #expect(list.items.count == 30)
  }

  @Test func aFailedReloadKeepsTheListAndItsTime() async throws {
    let server = ActivityServer(transfers(3))
    let (list, _) = try make(server)
    await list.update()
    let readAt = try #require(list.readAt)
    server.setDown(true)
    await list.reload()
    #expect(list.items.count == 3)
    #expect(list.problem == .noAnswer)
    #expect(list.readAt == readAt)
    #expect(!list.isSaved)
  }

  /// Otherwise coming back from a detail would jump to the top of the list.
  @Test func updateLoadsOnlyWhenTheAccountIsNewer() async throws {
    let server = ActivityServer(transfers(40))
    let (list, account) = try make(server)
    await account.refresh()
    await list.update()
    await list.loadOlder()
    let before = server.requests.count
    await list.update()
    #expect(server.requests.count == before)
    #expect(list.items.count == 40)

    // As after a payment.
    server.arrive(Entry())
    await account.refresh()
    await list.update()
    #expect(list.items.first?.id == server.entries.first?.id)
  }

  // MARK: - Filters

  @Test func everyKnownTypeHasExactlyOneFilter() {
    let types = ActivityFilter.allCases.flatMap(\.types)
    #expect(types.count == Set(types).count)
    // The API refuses a type it doesn't know.
    #expect(Set(types) == Set(ActivityType.allCases).subtracting([.other]))
    #expect(ActivityFilter.all.types.isEmpty)
  }

  @Test func sendsTheTypesWithEveryPage() async throws {
    let kinds: [ActivityType] = [.refund, .transfer, .reversal]
    let server = ActivityServer((0..<90).map { Entry(type: kinds[$0 % 3]) })
    let (list, _) = try make(server)
    list.choose(.refunds)
    try await until("it is loaded") { list.loading == nil }
    while list.hasOlder { await list.loadOlder() }
    #expect(server.requests.count == 3)
    #expect(server.requests.allSatisfy { $0.types == ["REFUND", "REVERSAL"] })
    #expect(list.items.map(\.id) == server.entries.filter { $0.type != .transfer }.map(\.id))
  }

  @Test func anEmptyPageIsNotTheEnd() async throws {
    let server = ActivityServer(transfers(70) + [Entry(type: .fee)])
    let (list, _) = try make(server)
    list.choose(.fees)
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.count == 1)
    #expect(server.requests.count == 3)
    #expect(!list.isPaused)
  }

  @Test func manyEmptyPagesPauseInsteadOfLoadingForever() async throws {
    let server = ActivityServer(transfers(30 * 6) + [Entry(type: .fee)])
    let (list, _) = try make(server)
    list.choose(.fees)
    try await until("it is loaded") { list.loading == nil }
    #expect(server.requests.count == ActivityList.pagesPerStep)
    #expect(list.isPaused && list.hasOlder && list.items.isEmpty)

    await list.loadOlder()
    #expect(list.items.count == 1)
    #expect(!list.isPaused && !list.hasOlder)
  }

  @Test func anErrorAfterAnEmptyPageContinuesFromThere() async throws {
    let server = ActivityServer(transfers(40) + [Entry(type: .fee)])
    let (list, _) = try make(server)
    server.fail(afterPages: 1)
    list.choose(.fees)
    try await until("it is loaded") { list.loading == nil }
    #expect(list.olderProblem == .noAnswer && list.items.isEmpty && list.hasOlder)
    await list.loadOlder()
    #expect(list.items.count == 1)
    #expect(server.requests.last?.cursor != nil)
  }

  @Test func aLateAnswerForTheOldFilterIsNeverShown() async throws {
    let server = ActivityServer([Entry(type: .deposit), Entry(type: .fee), Entry()])
    let (list, _) = try make(server)
    server.hold()
    list.choose(.deposits)
    try await until("a request waits") { server.heldCount == 1 }
    list.choose(.fees)
    try await until("both wait") { server.heldCount == 2 }

    server.releaseFirst()
    for _ in 0..<200 { await Task.yield() }
    #expect(list.items.isEmpty)
    #expect(list.loading == .newest)

    server.release()
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.map(\.type) == [.fee])
  }

  @Test func aLateErrorForTheOldFilterIsNeverShown() async throws {
    let server = ActivityServer([Entry(type: .fee)])
    let (list, _) = try make(server)
    server.hold()
    server.setDown(true)
    list.choose(.deposits)
    try await until("a request waits") { server.heldCount == 1 }
    server.setDown(false)
    list.choose(.fees)
    try await until("both wait") { server.heldCount == 2 }
    server.releaseFirst()
    for _ in 0..<200 { await Task.yield() }
    #expect(list.problem == nil && list.loading == .newest)
    server.release()
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.count == 1)
  }

  @Test func theOldFiltersEntriesDisappearAtOnce() async throws {
    let server = ActivityServer(transfers(3))
    let (list, _) = try make(server)
    await list.update()
    server.hold()
    list.choose(.fees)
    #expect(list.items.isEmpty && list.loading == .newest)
    server.release()
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.isEmpty && !list.hasOlder && list.problem == nil)
  }

  // MARK: - Offline and signed out

  @Test func offlineShowsTheSavedPageAndItsTime() async throws {
    let server = ActivityServer(transfers(40) + [Entry(type: .fee)])
    server.arrive(Entry(type: .deposit))
    let (list, account) = try make(server)
    await account.refresh()
    server.setDown(true)
    await list.update()
    #expect(list.items == account.snapshot?.activity.items)
    #expect(list.isSaved && !list.hasOlder)
    #expect(list.readAt == account.snapshot?.readAt)
    #expect(list.problem == .noAnswer)

    // The filter works on what is saved, and a fee that isn't saved is not claimed to be missing.
    list.choose(.deposits)
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.map(\.type) == [.deposit])
    #expect(list.isSaved)
    list.choose(.fees)
    try await until("it is loaded") { list.loading == nil }
    #expect(list.items.isEmpty && !list.isSaved && list.problem == .noAnswer)

    // Coming back to the screen tries again.
    server.setDown(false)
    await list.update()
    #expect(list.items.map(\.type) == [.fee])
    #expect(list.problem == nil)
  }

  @Test func aClosedListShowsAndLoadsNothing() async throws {
    let server = ActivityServer(transfers(40))
    let (list, account) = try make(server)
    await account.refresh()
    await list.update()
    server.hold()
    let older = Task { await list.loadOlder() }
    try await until("a request waits") { server.heldCount == 1 }
    list.close()
    #expect(list.items.isEmpty && list.loading == nil)
    server.release()
    await older.value
    #expect(list.items.isEmpty)

    let before = server.requests.count
    await list.update()
    await list.reload()
    list.choose(.fees)
    #expect(server.requests.count == before)
    #expect(list.loading == nil)
  }

  // MARK: - Detail

  private func item(transfer: UUID? = nil, hold: UUID? = nil) -> ActivityItem {
    ActivityItem(
      entryId: UUID(), type: .transfer, amountMinor: -500, currency: "USD", createdAt: .now,
      counterparty: nil, transferId: transfer, holdId: hold)
  }

  private func transferJSON(_ id: UUID, _ direction: String, fee: Int?) -> String {
    """
    {"transferId": "\(id)", "direction": "\(direction)", "amountMinor": 500, "currency": "USD",
     "createdAt": "2026-12-30T18:00:00Z", \(fee.map { #""feeMinor": \#($0),"# } ?? "")
     "refundedMinor": 200, "reversed": false, "history": [
      {"type": "SENT", "amountMinor": 500, "createdAt": "2026-12-30T18:00:00Z"},
      {"type": "REFUNDED", "amountMinor": 200, "createdAt": "2026-12-30T19:00:00Z"},
      {"type": "BLESSED", "amountMinor": 1, "createdAt": "2026-12-30T20:00:00Z"}]}
    """
  }

  @Test(arguments: [
    ("SENT", 25, 25), ("SENT", 0, nil), ("RECEIVED", nil, nil), ("RECEIVED", 25, nil),
  ])
  func aTransferWithItsHistory(direction: String, fee: Int?, shown: Int64?) async throws {
    let id = UUID()
    let server = ActivityServer([])
    server.setDetail(id.uuidString, 200, transferJSON(id, direction, fee: fee))
    let detail = ActivityDetail(item: item(transfer: id), api: try api(server))
    #expect(detail.state == .loading)
    await detail.load()
    guard case .transfer(let transfer) = detail.state else {
      Issue.record("No transfer, but \(detail.state)")
      return
    }
    #expect(transfer.history.map(\.type) == [.sent, .refunded, .other])
    #expect(transfer.history.map(transfer.amount(of:)) == [usd(500), usd(200), usd(1)])
    #expect(transfer.fee == shown.map(usd))
  }

  @Test func aHoldWithItsHistory() async throws {
    let id = UUID()
    let server = ActivityServer([])
    server.setDetail(
      id.uuidString, 200,
      """
      {"holdId": "\(id)", "role": "PAYER", "status": "CAPTURED", "amountMinor": 900,
       "capturedMinor": 700, "currency": "USD", "createdAt": "2026-12-30T18:00:00Z",
       "expiresAt": "2027-01-06T18:00:00Z", "history": [
        {"type": "CREATED", "amountMinor": 900, "createdAt": "2026-12-30T18:00:00Z"},
        {"type": "CAPTURED", "amountMinor": 700, "createdAt": "2026-12-30T19:00:00Z"}]}
      """)
    let detail = ActivityDetail(item: item(hold: id), api: try api(server))
    await detail.load()
    guard case .hold(let hold) = detail.state else {
      Issue.record("No hold, but \(detail.state)")
      return
    }
    #expect(hold.captured == usd(700))
    #expect(hold.history.map(\.type) == [.created, .captured])
  }

  @Test func aDepositAsksTheServerNothing() async throws {
    let server = ActivityServer([])
    let detail = ActivityDetail(item: item(), api: try api(server))
    await detail.load()
    #expect(detail.state == .nothingMore)
    #expect(server.mostOpen == 0)
  }

  @Test func aDetailThatFailedCanBeRetried() async throws {
    let id = UUID()
    let server = ActivityServer([])
    let detail = ActivityDetail(item: item(transfer: id), api: try api(server))
    server.setDown(true)
    await detail.load()
    #expect(detail.state == .failed(.noAnswer))
    server.setDown(false)
    await detail.load()
    #expect(detail.state == .notFound)
    server.setDetail(id.uuidString, 200, transferJSON(id, "SENT", fee: 0))
    await detail.load()
    guard case .transfer = detail.state else {
      Issue.record("No transfer, but \(detail.state)")
      return
    }
  }

  @Test func aDetailThatIsGoneNoLongerChanges() async throws {
    let id = UUID()
    let server = ActivityServer([])
    server.setDetail(id.uuidString, 200, transferJSON(id, "SENT", fee: 0))
    let detail = ActivityDetail(item: item(transfer: id), api: try api(server))
    server.hold()
    let screen = Task { await detail.load() }
    try await until("a request waits") { server.heldCount == 1 }
    screen.cancel()
    server.release()
    await screen.value
    #expect(detail.state == .loading)
  }

  // MARK: - Random

  /// Random pages, arrivals, filters, errors and quick taps. What is shown must always be the newest
  /// entries of the chosen filter as they were at the last start, without a gap.
  ///
  /// To repeat a failure, run with the seed that it printed: `ACTIVITY_SEED=123 swift test`.
  @Test func randomScrollingLeavesNoGapsAndRepeatsNothing() async throws {
    let given = ProcessInfo.processInfo.environment["ACTIVITY_SEED"].flatMap(UInt64.init)
    let first = given ?? UInt64.random(in: 0...UInt64(UInt32.max))
    print("Activity seed \(first)")
    for seed in first..<(first + (given == nil ? 200 : 1)) {
      let dice = Dice(seed: seed)
      let types = ActivityType.allCases.filter { $0 != .other }
      @Sendable func entry() -> Entry { Entry(type: types[dice.roll(0...(types.count - 1))]) }
      let server = ActivityServer((0..<dice.roll(0...150)).map { _ in entry() }) {
        dice.roll(1...30)
      }
      let api = try api(server)
      let list = ActivityList(
        owner: alice.account, api: api,
        account: Account(owner: alice.account, api: api, store: Self.store), now: clock.now)
      // What the server had when the list last started from the newest.
      var atStart = server.entries
      await list.update()

      func check(_ step: String) {
        let types = list.filter.types
        let expected = atStart.filter {
          types.isEmpty || types.contains($0.type)
        }
        let shown = list.items.map(\.id)
        #expect(
          shown == expected.prefix(shown.count).map(\.id), "ACTIVITY_SEED=\(seed), after \(step)")
        if !list.hasOlder, list.problem == nil {
          #expect(shown.count == expected.count, "ACTIVITY_SEED=\(seed), ended early, \(step)")
        }
      }

      for _ in 0..<30 {
        switch dice.roll(0...9) {
        case 0...4:
          // Several rows ask at once, and something may arrive in between.
          let rows = (0..<dice.roll(1...3)).map { _ in Task { await list.loadOlder() } }
          if dice.roll(0...1) == 0 { server.arrive(entry()) }
          for row in rows { await row.value }
          check("scrolling")
        case 5, 6:
          server.arrive(entry())
          check("an arrival")
        case 7:
          // If fewer pages are read now, it happens in a later step.
          server.fail(afterPages: dice.roll(0...2))
          await list.loadOlder()
          check("an error")
        case 8:
          atStart = server.entries
          await list.reload()
          if list.problem != nil { await list.reload() }
          check("a reload")
        default:
          // Changes its mind quickly.
          for _ in 0..<dice.roll(1...3) {
            let filters = ActivityFilter.allCases
            let filter = filters[dice.roll(0...(filters.count - 1))]
            // Choosing the same one again doesn't start again.
            if filter != list.filter { atStart = server.entries }
            list.choose(filter)
            if dice.roll(0...1) == 0 { await Task.yield() }
          }
          try await until("it is loaded") { list.loading == nil }
          if list.problem != nil { await list.reload() }
          check("another filter")
        }
      }
      // At most one step for each entry. A mistake must fail here, not hang.
      for _ in 0...atStart.count where list.hasOlder { await list.loadOlder() }
      #expect(!list.hasOlder, "ACTIVITY_SEED=\(seed), never ended")
      check("the end")
    }
  }

  private static let store: WalletStore = {
    do { return try WalletStore.open(in: Phone.newFolder()) } catch { fatalError("\(error)") }
  }()
}
