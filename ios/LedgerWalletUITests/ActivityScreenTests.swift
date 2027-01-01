import Foundation
import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct ActivityScreenTests {

  /// Each has an amount of its own, from $1.00 on, so that a test can find it.
  private func transfers(_ count: Int) -> [FakeLedger.Entry] {
    (0..<count).map {
      FakeLedger.Entry(
        type: "TRANSFER", amountMinor: -(100 + $0), counterparty: "bob", minutesAgo: $0)
    }
  }

  /// A row is one sentence for VoiceOver. This finds it by a part of that.
  private func row(_ text: String, in app: XCUIApplication) -> XCUIElement {
    app.buttons.matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
  }

  /// Signed in, with Home loaded and so the first page saved.
  private func start(_ change: (inout FakeLedger.State) -> Void) async throws -> ScreenTest {
    let test = try await ScreenTest(FakeLedger(change))
    try #require(await test.app.staticTexts["$250.00"].appears())
    return test
  }

  private func openActivity(_ app: XCUIApplication) async throws {
    try await app.tabBars.buttons["Activity"].press(until: {
      app.navigationBars["Activity"].exists
    })
  }

  private func choose(
    _ filter: String, in app: XCUIApplication, until result: XCUIElement
  ) async throws {
    let choice = app.buttons[filter]
    try await app.navigationBars.buttons["Filter"].press(until: { choice.exists })
    try await choice.press(until: { result.exists })
  }

  /// Limited by time and not by a number of swipes: for a moment, all of them can be lost.
  private func scroll(to element: XCUIElement, in app: XCUIApplication) async throws -> Bool {
    let clock = ContinuousClock()
    let end = clock.now + .seconds(90)
    while clock.now < end {
      if try await eventually(within: .milliseconds(300), { element.exists && element.isHittable })
      {
        return true
      }
      app.swipeUp(velocity: .fast)
    }
    return false
  }

  @Test func scrollsPastOnePageWhileMoneyArrives() async throws {
    let test = try await start { $0.entries = transfers(70) }
    try await openActivity(test.app)
    try #require(await row("Sent, Bob Example, -$1.00", in: test.app).appears())

    test.server.with {
      $0.entries.insert(.init(type: "DEPOSIT", amountMinor: 99_00), at: 0)
    }
    #expect(try await scroll(to: row("-$1.69", in: test.app), in: test.app))
    // One for Home, and three pages of 30 here.
    let pages = test.server.with { $0.requests.filter { $0.hasSuffix("/activity") }.count }
    #expect(pages == 4)
  }

  @Test func pullingDownShowsWhatIsNew() async throws {
    let test = try await start { $0.entries = transfers(3) }
    try await openActivity(test.app)
    let first = row("-$1.00", in: test.app)
    try #require(await first.appears())
    test.server.with { $0.entries.insert(.init(type: "DEPOSIT", amountMinor: 99_00), at: 0) }

    let top = first.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
    top.press(forDuration: 0.1, thenDragTo: top.withOffset(CGVector(dx: 0, dy: 400)))
    #expect(await row("Test money added, +$99.00", in: test.app).appears())
    #expect(await first.appears())
  }

  @Test func filtersByType() async throws {
    let test = try await start {
      $0.entries = transfers(40) + [.init(type: "FEE", amountMinor: -25, minutesAgo: 90)]
    }
    try await openActivity(test.app)
    let sent = row("-$1.00", in: test.app)
    try #require(await sent.appears())

    // It is on the second page, so the server must have looked for it.
    try await choose("Fees", in: test.app, until: row("Fee, -$0.25", in: test.app))
    #expect(!sent.exists)

    try await choose(
      "Refunds and reversals", in: test.app, until: test.app.staticTexts["Nothing found"])

    try await choose("All activity", in: test.app, until: sent)
  }

  @Test func opensADetailWithItsHistory() async throws {
    let id = UUID()
    let test = try await start {
      $0.entries = [
        .init(type: "TRANSFER", amountMinor: -20_00, counterparty: "bob", transferID: id)
      ]
      $0.details[id] = """
        {"transferId": "\(id)", "direction": "SENT", "amountMinor": 2000, "currency": "USD",
         "counterparty": {"username": "bob", "displayName": "Bob Example"}, "feeMinor": 25,
         "createdAt": "\(FakeLedger.time(minutesAgo: 60))", "refundedMinor": 750,
         "reversed": false, "history": [
          {"type": "SENT", "amountMinor": 2000, "createdAt": "\(FakeLedger.time(minutesAgo: 60))"},
          {"type": "REFUNDED", "amountMinor": 500,
           "createdAt": "\(FakeLedger.time(minutesAgo: 30))"},
          {"type": "REFUNDED", "amountMinor": 250,
           "createdAt": "\(FakeLedger.time(minutesAgo: 10))"}]}
        """
    }
    let app = test.app
    try await openActivity(app)
    let sent = row("-$20.00", in: app)
    try #require(await sent.appears())

    test.server.with { $0.isDown = true }
    try await sent.press(until: { app.buttons["Try again"].exists })
    test.server.with { $0.isDown = false }

    let refunds = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Refunded,'"))
    try await app.buttons["Try again"].press(until: { refunds.firstMatch.exists })
    #expect(try await eventually { refunds.count == 2 })
    for fact in ["Fee, $0.25", "Refunded in total, $7.50"] {
      #expect(await app.staticTexts[fact].appears(), "\(fact) is missing")
    }
  }

  @Test func anErrorFurtherDownKeepsTheListAndCanBeRetried() async throws {
    let test = try await start { $0.entries = transfers(40) }
    try await openActivity(test.app)
    try #require(await row("-$1.00", in: test.app).appears())
    test.server.with { $0.isDown = true }

    let retry = test.app.buttons["Try again"]
    #expect(try await scroll(to: retry, in: test.app))
    #expect(await row("-$1.29", in: test.app).appears())
    test.server.with { $0.isDown = false }
    let older = row("-$1.30", in: test.app)
    try await retry.press(until: { older.exists })
    #expect(try await scroll(to: row("-$1.39", in: test.app), in: test.app))
  }

  @Test func offlineShowsTheSavedActivityAndItsTime() async throws {
    let test = try await start {
      $0.entries = transfers(40) + [.init(type: "FEE", amountMinor: -25, minutesAgo: 90)]
    }
    test.server.with { $0.isDown = true }
    let app = test.app
    try await openActivity(app)
    #expect(await row("-$1.00", in: app).appears())
    let note = app.staticTexts["Can't connect. Check your internet connection."]
    #expect(await note.appears())
    let time = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'Last updated'"))
    #expect(await time.firstMatch.appears())

    // No fee was saved. That doesn't mean that there is none.
    try await choose("Fees", in: app, until: app.staticTexts["Can't show your activity"])
    test.server.with { $0.isDown = false }
    let fee = row("-$0.25", in: app)
    try await app.buttons["Try again"].press(until: { fee.exists })
  }

  @Test func anEmptyAccountSaysSo() async throws {
    let test = try await start { _ in }
    try await openActivity(test.app)
    #expect(await test.app.staticTexts["No activity yet"].appears())
  }
}
