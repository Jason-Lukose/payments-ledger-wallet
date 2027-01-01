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

  /// Opens the sheet and types, but doesn't confirm.
  private func type(_ amount: String, in test: ScreenTest) async throws {
    let app = test.app
    let open = app.buttons["Add test money"]
    try #require(await test.wait { open.exists })
    open.tap()
    let field = app.textFields["Amount"]
    try #require(await test.wait { field.exists })
    field.tap()
    field.typeText(amount)
  }

  @Test func showsTheBalance() async throws {
    let test = try await ScreenTest()
    #expect(await test.wait { test.app.staticTexts["$250.00"].exists })
    #expect(test.app.staticTexts["Test money only. It has no real value."].exists)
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
    try #require(await test.wait { app.staticTexts["$250.00"].exists })
    #expect(app.staticTexts["On hold, $30.00"].exists)
    app.swipeUp()
    let fifth = app.staticTexts.matching(Self.containing("-$5.00")).firstMatch
    #expect(await test.wait { fifth.exists })
    #expect(app.staticTexts.matching(Self.containing("-$6.00")).count == 0)
    #expect(app.staticTexts["The Activity tab shows everything."].exists)
  }

  @Test func anEmptyAccountSaysWhatToDo() async throws {
    let test = try await ScreenTest(FakeLedger { $0.availableMinor = 0 })
    let app = test.app
    #expect(await test.wait { app.staticTexts["$0.00"].exists })
    #expect(app.staticTexts["Nothing yet. Add test money to start."].exists)
  }

  @Test func twoTapsAddTestMoneyOnce() async throws {
    let test = try await ScreenTest()
    try await type("25", in: test)
    test.app.buttons["Add"].doubleTap()
    #expect(await test.wait { test.app.staticTexts["$275.00"].exists })
    #expect(!test.app.textFields["Amount"].exists)
    #expect(test.server.with { $0.payments.map(\.amountMinor) } == [25_00])
  }

  @Test func tooMuchTestMoneyIsRefusedInWords() async throws {
    let test = try await ScreenTest()
    try await type("1000000.01", in: test)
    test.app.buttons["Add"].tap()
    let reason = test.app.staticTexts["You can add at most $1,000,000.00 at a time."]
    #expect(await test.wait { reason.exists })
    #expect(test.server.with { $0.requests.filter { $0.hasPrefix("POST") } } == [])
  }

  @Test func noNewPaymentWhileOneIsUnfinished() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 100) })
    let app = test.app
    try await type("25", in: test)
    app.buttons["Add"].tap()
    #expect(await test.wait { app.staticTexts[Self.unfinished].exists })
    #expect(!app.buttons["Send"].isEnabled)
    #expect(!app.buttons["Add test money"].isEnabled)

    test.server.with { $0.faults = [] }
    #expect(await test.wait { app.staticTexts["$275.00"].exists })
    #expect(await test.wait { !app.staticTexts[Self.unfinished].exists })
    #expect(app.buttons["Send"].isEnabled)
    #expect(test.server.with { $0.payments.count } == 1)
  }

  @Test func anErrorWithoutAnyDataCanBeRetried() async throws {
    let test = try await ScreenTest(FakeLedger { $0.balanceFails = true })
    let app = test.app
    #expect(await test.wait { app.staticTexts["Can't show your wallet"].exists })
    #expect(!app.buttons["Send"].exists)

    test.server.with { $0.balanceFails = false }
    app.buttons["Try again"].tap()
    #expect(await test.wait { app.staticTexts["$250.00"].exists })
    #expect(!app.staticTexts["Can't show your wallet"].exists)
  }

  @Test func offlineShowsOldDataWithItsTimeAndNoPayments() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try #require(await test.wait { app.staticTexts["$250.00"].exists })
    test.server.with { $0.isDown = true }
    try await test.restart()

    let warning = app.staticTexts["This may be out of date"]
    #expect(await test.wait { warning.exists })
    #expect(app.staticTexts["$250.00"].exists)
    #expect(app.staticTexts.matching(Self.containing("Last updated")).count == 1)
    #expect(!app.buttons["Send"].isEnabled)
    #expect(!app.buttons["Add test money"].isEnabled)
    #expect(app.staticTexts["You can't send or add money without a connection."].exists)

    test.server.with {
      $0.isDown = false
      $0.availableMinor = 300_00
    }
    app.buttons["Try again"].tap()
    #expect(await test.wait { app.staticTexts["$300.00"].exists })
    #expect(await test.wait { !warning.exists })
    #expect(app.buttons["Send"].isEnabled)
  }

  @Test func pullingDownRefreshes() async throws {
    let test = try await ScreenTest()
    try #require(await test.wait { test.app.staticTexts["$250.00"].exists })
    test.server.with { $0.availableMinor = 300_00 }
    test.app.staticTexts["Available"].press(
      forDuration: 0.1, thenDragTo: test.app.tabBars.firstMatch)
    #expect(await test.wait { test.app.staticTexts["$300.00"].exists })
  }
}
