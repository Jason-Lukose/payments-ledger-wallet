import Foundation
import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct SettingsScreenTests {

  private func openSettings(_ test: ScreenTest) async throws {
    let app = test.app
    let settings = app.tabBars.buttons["Settings"]
    try #require(await test.wait { settings.exists })
    settings.tap()
    try #require(await test.wait { app.staticTexts["Signed in as Alice Example"].exists })
  }

  private func saveLimit(_ amount: String, in test: ScreenTest) async throws {
    let app = test.app
    app.buttons["Change limit"].tap()
    let field = app.textFields["Amount"]
    try #require(await test.wait { field.exists })
    field.tap()
    field.typeText(amount)
    app.buttons["Save"].tap()
  }

  @Test func aLowerLimitIsSavedWithoutAQuestion() async throws {
    let test = try await ScreenTest()
    try await openSettings(test)
    #expect(test.app.staticTexts["Username, alice"].exists)
    #expect(test.app.staticTexts["Approval limit, $50.00"].exists)
    try await saveLimit("20", in: test)
    #expect(await test.wait { test.app.staticTexts["Approval limit, $20.00"].exists })

    try await test.restart()
    try await openSettings(test)
    #expect(test.app.staticTexts["Approval limit, $20.00"].exists)
  }

  /// The simulator has no passcode, but iOS asks for one there anyway. So this can't show what the app
  /// says on a phone without one; `LimitChangeTests` covers that the limit stays.
  @Test func aHigherLimitAsksAndStaysTheSameIfThatIsCancelled() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try await openSettings(test)
    try await saveLimit("80", in: test)

    // The question belongs to iOS, not to the app.
    let question = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    let reason = "Send up to $80.00 without Face ID or passcode"
    try #require(await test.wait { question.staticTexts[reason].exists })
    let result = app.staticTexts["Not confirmed. The limit hasn't changed."]
    // A tap is lost while the question is still moving.
    for _ in 0..<5 where !result.exists {
      let cancel = question.navigationBars.buttons["Cancel"]
      if cancel.exists { cancel.tap() }
      _ = await test.wait(.seconds(3)) { result.exists }
    }
    #expect(result.exists)
    app.buttons["Cancel"].tap()
    #expect(await test.wait { !app.textFields["Amount"].exists })
    #expect(app.staticTexts["Approval limit, $50.00"].exists)
  }

  @Test func signingOutLeavesNothingOnTheScreen() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try await openSettings(test)
    app.buttons["Sign out"].tap()
    #expect(await test.wait { app.buttons["Sign in"].exists })
    #expect(!app.tabBars.firstMatch.exists)
    let personal = NSPredicate(format: "label CONTAINS[c] 'alice' OR label CONTAINS '$'")
    #expect(app.staticTexts.matching(personal).count == 0)
  }

  @Test func signingOutWithAnUnfinishedPaymentSaysWhatHappensToIt() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 100) })
    let app = test.app
    let add = app.buttons["Add test money"]
    try #require(await test.wait { add.exists })
    add.tap()
    let field = app.textFields["Amount"]
    try #require(await test.wait { field.exists })
    field.tap()
    field.typeText("25")
    app.buttons["Add"].tap()
    try #require(await test.wait { !field.exists })

    try await openSettings(test)
    app.buttons["Sign out"].tap()
    let question = app.alerts["Your payment isn't finished"]
    try #require(await test.wait { question.exists })
    question.buttons["Cancel"].tap()
    #expect(await test.wait { !question.exists })
    #expect(app.staticTexts["Signed in as Alice Example"].exists)

    app.buttons["Sign out"].tap()
    try #require(await test.wait { question.exists })
    question.buttons["Sign out"].tap()
    #expect(await test.wait { app.buttons["Sign in"].exists })
  }
}
