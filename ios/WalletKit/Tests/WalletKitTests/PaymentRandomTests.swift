import Foundation
import Synchronization
import Testing

@testable import WalletKit

/// Many random stories of bad connections, slow servers, restarts, sign-outs and quick taps. After
/// every step the app may only claim what is true on the server, and in the end everything settles.
///
/// To repeat a failure, run with the seed that it printed: `PAYMENT_SEED=123 swift test`.
@MainActor
struct PaymentRandomTests {

  @Test func moneyMovesOnceAndTheAppNeverClaimsMore() async throws {
    let environment = ProcessInfo.processInfo.environment
    let given = environment["PAYMENT_SEED"].flatMap(UInt64.init)
    var store = try WalletStore.open(in: Phone.newFolder())
    var totals = Story.Totals()

    let first = given ?? UInt64.random(in: 0...UInt64(UInt32.max))
    print("Seed \(first)")
    for seed in first..<(first + (given == nil ? 1_000 : 1)) {
      // Opening a file is slow, and so is one with thousands of payments.
      if (seed - first) % 50 == 49 { store = try WalletStore.open(in: Phone.newFolder()) }
      let story = try Story(seed: seed, store: store)
      do {
        try await story.play()
      } catch {
        Issue.record("PAYMENT_SEED=\(seed): \(error)\n\(story.log.joined(separator: "\n"))")
        return
      }
      totals.add(story.totals)
      if given != nil { print(story.log.joined(separator: "\n")) }
    }
    print("Seed \(first): \(totals)")
    if given == nil {
      // Otherwise the stories were too tame to prove anything.
      #expect(totals.done > 500 && totals.refused > 300 && totals.repeated > 5_000)
      #expect(totals.lateMovements > 20)
    }
  }
}

@MainActor
private final class Story {
  struct Totals: CustomStringConvertible {
    var done = 0
    var refused = 0
    /// Attempts after the first.
    var repeated = 0
    /// Payments that a slow request carried out after the phone had given up on it.
    var lateMovements = 0

    mutating func add(_ other: Totals) {
      done += other.done
      refused += other.refused
      repeated += other.repeated
      lateMovements += other.lateMovements
    }
    var description: String {
      "\(done) done, \(refused) refused, \(repeated) repeated, \(lateMovements) carried out late"
    }
  }

  struct Failure: Error, CustomStringConvertible {
    let description: String
  }

  private(set) var log: [String] = []
  private(set) var totals = Totals()

  private let dice: Dice
  private let phone: Phone
  private let alice = User(username: "alice")
  private let bob = User(username: "bob")
  /// Opens a wallet at some point, or never.
  private let carol = User(username: "carol")
  /// Confirmed payments and who confirmed them.
  private var confirmed: [UUID: (user: User, draft: PaymentDraft)] = [:]
  private var outcomes: [UUID: PaymentOutcome] = [:]

  init(seed: UInt64, store: WalletStore) throws {
    dice = Dice(seed: seed)
    phone = try Phone(alice, others: [bob], store: store)
    phone.random = { [dice] in dice.roll($0) }
    phone.server.chooseFaults { [dice] in Self.fault(dice) }
  }

  func play() async throws {
    try await phone.killAndReopen()
    for _ in 0..<dice.roll(5...25) {
      try await step()
      try await check()
    }
    // From now on the network works, and everyone signs in once more.
    phone.server.chooseFaults(nil)
    phone.storage.breakSaving(false)
    for user in [alice, bob, alice] {
      log.append("\(user.username) signs in, and the network works")
      try await phone.signIn(as: user)
      phone.server.release()
      try await phone.untilQuiet()
      try await phone.wait(Payments.serverLimit + .seconds(60))
      try await check()
      try expect(phone.payments.current?.isFinished ?? true, "settled in the end")
    }
    try expect(Set(outcomes.keys) == Set(confirmed.keys), "every payment has a result")
    totals.repeated = phone.server.requests.count - Set(phone.server.requests).count
  }

  private func step() async throws {
    switch dice.roll(1...20) {
    case 1...6:
      try await tap()
    case 7...11:
      let seconds = dice.roll(1...90)
      log.append("wait \(seconds) s")
      try await phone.wait(.seconds(seconds))
    case 12:
      log.append("wait longer than the server's limit")
      try await phone.wait(Payments.serverLimit + .seconds(dice.roll(0...60)))
    case 13:
      log.append("foreground")
      phone.payments.retryNow()
    case 14:
      log.append("the waiting answer comes")
      phone.server.release()
    case 15, 16:
      log.append("kill and reopen")
      try await phone.killAndReopen()
    case 17:
      let next = phone.user == alice ? bob : alice
      log.append("sign out, and \(next.username) signs in")
      try await phone.signIn(as: next)
    case 18:
      log.append("carol opens a wallet")
      phone.server.signUp(carol)
    case 19:
      let isBroken = dice.roll(1...2) == 1
      log.append(isBroken ? "the disk is full" : "the disk has space")
      phone.storage.breakSaving(isBroken)
    default:
      log.append("dismiss")
      await phone.payments.dismiss()
    }
    try await phone.untilQuiet()
  }

  /// One to three quick taps, on the same review or on two different ones.
  private func tap() async throws {
    let first = draft()
    let drafts = [[first], [first, first], [first, first, draft()]][dice.roll(0...2)]
    let user = phone.user
    let payments = phone.payments
    let taps = drafts.map { draft in
      Task {
        do {
          try await payments.confirm(draft)
          return true
        } catch { return false }
      }
    }
    for (draft, tap) in zip(drafts, taps) {
      let isConfirmed = await tap.value
      log.append("\(user.username) taps \(draft.amount.minorUnits): \(isConfirmed)")
      if isConfirmed {
        try expect(confirmed[draft.id] == nil, "a review is confirmed once")
        confirmed[draft.id] = (user, draft)
      }
    }
  }

  private func draft() -> PaymentDraft {
    // Sometimes more than anyone has.
    let amount = usd(Int64(dice.roll(1...6) == 1 ? 90_000_000 : dice.roll(1...20_000)))
    let others = [alice, bob, carol].filter { $0 != phone.user }
    switch dice.roll(1...8) {
    case 1: return PaymentDraft(.deposit, amount: amount)
    case 2: return PaymentDraft(.transfer(to: phone.user.person), amount: amount)
    default:
      return PaymentDraft(.transfer(to: others[dice.roll(0...1)].person), amount: amount)
    }
  }

  nonisolated private static func fault(_ dice: Dice) -> FakeServer.Fault {
    let work: FakeServer.Fault.Work =
      switch dice.roll(1...4) {
      case 1: .never
      case 2: .later(.seconds(dice.roll(1...300)))
      default: .now
      }
    return switch dice.roll(1...14) {
    case 1...3: .none
    case 4...6: .init(work: work, reply: .lost)
    case 7, 8: .init(work: work, reply: .waits)
    case 9: .init(work: work, reply: .problem(500, "INTERNAL_ERROR"))
    case 10: .init(work: work, reply: .problem(503, "SERVICE_UNAVAILABLE"))
    case 11: .init(work: work, reply: .text(200, "<html>Welcome</html>"))
    case 12: .refused(409, "REQUEST_IN_PROGRESS")
    case 13: .refused(429, "TOO_MANY_REQUESTS", retryAfter: dice.roll(1...60))
    default: .refused(401, "UNAUTHENTICATED")
    }
  }

  // MARK: - What must always be true

  private func check() async throws {
    let movements = Dictionary(grouping: phone.server.movements, by: \.key)
    totals.lateMovements = phone.server.lateMovements
    for (key, moved) in movements {
      let id = try #require(UUID(uuidString: key))
      guard let (user, draft) = confirmed[id] else {
        throw Failure(description: "money moved that nobody confirmed")
      }
      try expect(moved.count == 1, "money moved once")
      try expect(moved[0].user == user.account, "paid by the person who confirmed")
      try expect(moved[0].amountMinor == draft.amount.minorUnits, "the confirmed amount")
    }
    try expect(phone.server.mostOpenRequests <= 1, "one attempt at a time")

    if let current = phone.payments.current {
      try expect(current.owner == phone.user.account, "only one's own payment is visible")
      let state =
        switch current.state {
        case .sending: "sending"
        case .checking: "checking"
        case .finished(.done): "done"
        case .finished(let outcome): "\(outcome)"
        }
      log.append(
        "  \(current.amount.minorUnits) \(state), \(phone.server.requests.count) requests,"
          + " \(movements.count) moved")
      if case .finished(let outcome) = current.state {
        try expect(phone.storage.outcomes[current.id] == [outcome], "the saved result is shown")
      }
    }
    for (id, all) in phone.storage.outcomes {
      try expect(all.count == 1, "a payment finishes once")
      outcomes[id] = all[0]
    }
    // Also results from long ago must still be true.
    totals.done = 0
    totals.refused = 0
    for (id, outcome) in outcomes {
      let hasMoved = movements[id.uuidString] != nil
      switch outcome {
      case .done:
        try expect(hasMoved, "done means that money moved")
        totals.done += 1
      case .refused:
        try expect(!hasMoved, "refused means that no money moved")
        totals.refused += 1
      case .unclear:
        throw Failure(description: "a key was reused")
      }
    }
  }

  private func expect(_ condition: Bool, _ rule: String) throws {
    if !condition { throw Failure(description: "broken: \(rule)") }
  }
}

/// The same seed always gives the same numbers (SplitMix64).
private final class Dice: Sendable {
  private struct Generator: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
      state &+= 0x9e37_79b9_7f4a_7c15
      var z = state
      z = (z ^ (z >> 30)) &* 0xbf58_476d_1ce4_e5b9
      z = (z ^ (z >> 27)) &* 0x94d0_49bb_1331_11eb
      return z ^ (z >> 31)
    }
  }

  private let generator: Mutex<Generator>

  init(seed: UInt64) { generator = Mutex(Generator(state: seed)) }

  func roll(_ range: ClosedRange<Int>) -> Int {
    generator.withLock { Int.random(in: range, using: &$0) }
  }
}
