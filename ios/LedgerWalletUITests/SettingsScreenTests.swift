import Foundation
import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct SettingsScreenTests {

  private func openSettings(_ test: ScreenTest) async throws {
    let app = test.app
    let settings = app.tabBars.buttons["Settings"]
    try await settings.press()
    try #require(await app.staticTexts["Signed in as Alice Example"].appears())
  }

  private func saveLimit(_ amount: String, in test: ScreenTest) async throws {
    let app = test.app
    try await app.buttons["Change limit"].press()
    let field = app.textFields["Amount"]
    try await field.enter(amount)
    try await app.buttons["Save"].press()
  }

  @Test func aLowerLimitIsSavedWithoutAQuestion() async throws {
    let test = try await ScreenTest()
    try await openSettings(test)
    #expect(test.app.staticTexts["Username, alice"].exists)
    #expect(test.app.staticTexts["Approval limit, $50.00"].exists)
    try await saveLimit("20", in: test)
    #expect(await test.app.staticTexts["Approval limit, $20.00"].appears())

    test.restart()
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
    try #require(await question.staticTexts[reason].appears())
    let result = app.staticTexts["Not confirmed. The limit hasn't changed."]
    // A tap is lost while the question is still moving.
    for _ in 0..<5 where !result.exists {
      let cancel = question.navigationBars.buttons["Cancel"]
      if cancel.exists { cancel.tap() }
      _ = await result.appears(within: .seconds(3))
    }
    #expect(result.exists)
    try await app.buttons["Cancel"].press()
    #expect(await app.textFields["Amount"].disappears())
    #expect(app.staticTexts["Approval limit, $50.00"].exists)
  }

  @Test func signingOutLeavesNothingOnTheScreen() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try await openSettings(test)
    try await app.buttons["Sign out"].press()
    #expect(await app.buttons["Sign in"].appears())
    #expect(!app.tabBars.firstMatch.exists)
    let personal = NSPredicate(format: "label CONTAINS[c] 'alice' OR label CONTAINS '$'")
    #expect(app.staticTexts.matching(personal).count == 0)
  }

  @Test func signingOutWithAnUnfinishedPaymentSaysWhatHappensToIt() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 100) })
    let app = test.app
    let add = app.buttons["Add test money"]
    try await add.press()
    let field = app.textFields["Amount"]
    try await field.enter("25")
    try await app.buttons["Add"].press()
    try #require(await field.disappears())

    try await openSettings(test)
    try await app.buttons["Sign out"].press()
    let question = app.alerts["Your payment isn't finished"]
    try #require(await question.appears())
    try await question.buttons["Cancel"].press()
    #expect(await question.disappears())
    #expect(app.staticTexts["Signed in as Alice Example"].exists)

    try await app.buttons["Sign out"].press()
    try #require(await question.appears())
    try await question.buttons["Sign out"].press()
    #expect(await app.buttons["Sign in"].appears())
  }
}
