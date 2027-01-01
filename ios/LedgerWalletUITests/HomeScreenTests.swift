import Foundation
import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct HomeScreenTests {

  private static let unfinished =
    "Your last payment isn't finished yet. You can make a new one when its result is known."

  /// A row is one element, whose label is all its texts together.
  private static func containing(_ text: String) -> NSPredicate {
    NSPredicate(format: "label CONTAINS %@", text)
  }

  /// A line of activity. Its kind of element is up to `ActivityRow`.
  private static func row(_ text: String, in app: XCUIApplication) -> XCUIElement {
    app.descendants(matching: .any).matching(containing(text)).firstMatch
  }

  /// Opens the sheet and types, but doesn't confirm.
  private func type(_ amount: String, in test: ScreenTest) async throws {
    let app = test.app
    let open = app.buttons["Add test money"]
    let field = app.textFields["Amount"]
    try await open.press(until: { field.exists })
    try await field.enter(amount)
  }

  @Test func showsTheBalance() async throws {
    let test = try await ScreenTest()
    #expect(await test.app.staticTexts["$250.00"].appears())
    #expect(await test.app.staticTexts["Test money only. It has no real value."].appears())
    #expect(test.app.staticTexts.matching(Self.containing("On hold")).count == 0)
  }

  @Test func showsHeldMoneyAndTheNewestActivity() async throws {
    let server = FakeLedger { state in
      state.heldMinor = 30_00
      state.entries = (1...6).map {
        FakeLedger.Entry(
          type: "TRANSFER", amountMinor: -$0 * 1_00, counterparty: "bob", minutesAgo: $0)
      }
    }
    let test = try await ScreenTest(server)
    let app = test.app
    try #require(await app.staticTexts["$250.00"].appears())
    #expect(await app.staticTexts["On hold, $30.00"].appears())
    app.swipeUp()
    let fifth = Self.row("-$5.00", in: app)
    #expect(await fifth.appears())
    #expect(!Self.row("-$6.00", in: app).exists)
    #expect(await app.staticTexts["The Activity tab shows everything."].appears())
  }

  @Test func readsTheAccountOnceAtTheStartAndAgainAfterBeingAway() async throws {
    let test = try await ScreenTest()
    func reads() -> Int {
      test.server.with { $0.requests.filter { $0.hasSuffix("/activity") }.count }
    }
    try #require(await test.app.staticTexts["$250.00"].appears())
    // Time enough for a second one, if there were any.
    try await Task.sleep(for: .seconds(2))
    #expect(reads() == 1)

    XCUIDevice.shared.press(.home)
    let isAway = try await eventually { test.app.state != .runningForeground }
    try #require(isAway)
    test.server.with { $0.availableMinor = 300_00 }
    test.app.activate()
    #expect(await test.app.staticTexts["$300.00"].appears())
  }

  @Test func anEmptyAccountSaysWhatToDo() async throws {
    let test = try await ScreenTest(FakeLedger { $0.availableMinor = 0 })
    let app = test.app
    #expect(await app.staticTexts["$0.00"].appears())
    #expect(await app.staticTexts["Nothing yet. Add test money to start."].appears())
  }

  @Test func twoTapsAddTestMoneyOnce() async throws {
    let test = try await ScreenTest()
    try await type("25", in: test)
    let balance = test.app.staticTexts["$275.00"]
    try await test.app.buttons["Add"].press(twice: true, until: { balance.exists })
    #expect(!test.app.textFields["Amount"].exists)
    #expect(test.server.with { $0.payments.map(\.amountMinor) } == [25_00])
  }

  @Test func tooMuchTestMoneyIsRefusedInWords() async throws {
    let test = try await ScreenTest()
    try await type("1000000.01", in: test)
    let reason = test.app.staticTexts["You can add at most $1,000,000.00 at a time."]
    try await test.app.buttons["Add"].press(until: { reason.exists })
    #expect(test.server.with { $0.requests.filter { $0.hasPrefix("POST") } } == [])
  }

  @Test func noNewPaymentWhileOneIsUnfinished() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 100) })
    let app = test.app
    try await type("25", in: test)
    try await app.buttons["Add"].press(until: { app.staticTexts[Self.unfinished].exists })
    #expect(!app.buttons["Send"].isEnabled)
    #expect(!app.buttons["Add test money"].isEnabled)

    test.server.with { $0.faults = [] }
    #expect(await app.staticTexts["$275.00"].appears())
    #expect(await app.staticTexts[Self.unfinished].disappears())
    #expect(try await eventually { app.buttons["Send"].isEnabled })
    #expect(test.server.with { $0.payments.count } == 1)
  }

  @Test func anErrorWithoutAnyDataCanBeRetried() async throws {
    let test = try await ScreenTest(FakeLedger { $0.balanceFails = true })
    let app = test.app
    #expect(await app.staticTexts["Can't show your wallet"].appears())
    #expect(!app.buttons["Send"].exists)

    test.server.with { $0.balanceFails = false }
    try await app.buttons["Try again"].press(until: { app.staticTexts["$250.00"].exists })
    #expect(!app.staticTexts["Can't show your wallet"].exists)
  }

  @Test func offlineShowsOldDataWithItsTimeAndNoPayments() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try #require(await app.staticTexts["$250.00"].appears())
    test.server.with { $0.isDown = true }
    test.restart()

    let warning = app.staticTexts["This may be out of date"]
    #expect(await warning.appears())
    #expect(await app.staticTexts["$250.00"].appears())
    #expect(
      try await eventually { app.staticTexts.matching(Self.containing("Last updated")).count == 1 })
    #expect(!app.buttons["Send"].isEnabled)
    #expect(!app.buttons["Add test money"].isEnabled)
    #expect(await app.staticTexts["You can't send or add money without a connection."].appears())

    test.server.with {
      $0.isDown = false
      $0.availableMinor = 300_00
    }
    try await app.buttons["Try again"].press(until: { app.staticTexts["$300.00"].exists })
    #expect(await warning.disappears())
    #expect(try await eventually { app.buttons["Send"].isEnabled })
  }

  @Test func pullingDownRefreshes() async throws {
    let test = try await ScreenTest()
    try #require(await test.app.staticTexts["$250.00"].appears())
    test.server.with { $0.availableMinor = 300_00 }
    test.app.staticTexts["Available"].press(
      forDuration: 0.1, thenDragTo: test.app.tabBars.firstMatch)
    #expect(await test.app.staticTexts["$300.00"].appears())
  }
}
