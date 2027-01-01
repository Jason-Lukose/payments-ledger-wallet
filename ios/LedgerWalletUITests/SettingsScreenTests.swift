import Foundation
import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct SettingsScreenTests {

  private func openSettings(_ test: ScreenTest) async throws {
    let app = test.app
    let settings = app.tabBars.buttons["Settings"]
    try await settings.press(until: { app.staticTexts["Signed in as Alice Example"].exists })
  }

  private func saveLimit(
    _ amount: String, in test: ScreenTest, until isDone: () -> Bool
  ) async throws {
    let app = test.app
    let field = app.textFields["Amount"]
    try await app.buttons["Change limit"].press(until: { field.exists })
    try await field.enter(amount)
    try await app.buttons["Save"].press(until: isDone)
  }

  @Test func aLowerLimitIsSavedWithoutAQuestion() async throws {
    let test = try await ScreenTest()
    try await openSettings(test)
    #expect(await test.app.staticTexts["Username, alice"].appears())
    #expect(await test.app.staticTexts["Approval limit, $50.00"].appears())
    let newLimit = test.app.staticTexts["Approval limit, $20.00"]
    try await saveLimit("20", in: test, until: { newLimit.exists })

    test.restart()
    try await openSettings(test)
    #expect(await test.app.staticTexts["Approval limit, $20.00"].appears())
  }

  /// The simulator has no passcode, but iOS asks for one there anyway. So this can't show what the app
  /// says on a phone without one; `LimitChangeTests` covers that the limit stays.
  @Test func aHigherLimitAsksAndStaysTheSameIfThatIsCancelled() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try await openSettings(test)
    // The question belongs to iOS, not to the app.
    let question = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    let reason = question.staticTexts["Send up to $80.00 without Face ID or passcode"]
    try await saveLimit("80", in: test, until: { reason.exists })
    let result = app.staticTexts["Not confirmed. The limit hasn't changed."]
    try await question.navigationBars.buttons["Cancel"].press(until: { result.exists })
    let oldLimit = app.staticTexts["Approval limit, $50.00"]
    try await app.buttons["Cancel"].press(until: { oldLimit.exists && oldLimit.isHittable })
  }

  @Test func signingOutLeavesNothingOnTheScreen() async throws {
    let test = try await ScreenTest()
    let app = test.app
    try await openSettings(test)
    try await app.buttons["Sign out"].press(until: { app.buttons["Sign in"].exists })
    #expect(!app.tabBars.firstMatch.exists)
    let personal = NSPredicate(format: "label CONTAINS[c] 'alice' OR label CONTAINS '$'")
    #expect(app.staticTexts.matching(personal).count == 0)
  }

  @Test func signingOutWithAnUnfinishedPaymentSaysWhatHappensToIt() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 100) })
    let app = test.app
    let add = app.buttons["Add test money"]
    let field = app.textFields["Amount"]
    try await add.press(until: { field.exists })
    try await field.enter("25")
    let checking = app.staticTexts["Checking…"]
    try await app.buttons["Add"].press(until: { checking.exists })

    try await openSettings(test)
    let question = app.alerts["Your payment isn't finished"]
    try await app.buttons["Sign out"].press(until: { question.exists })
    let name = app.staticTexts["Signed in as Alice Example"]
    try await question.buttons["Cancel"].press(until: { name.exists && name.isHittable })

    try await app.buttons["Sign out"].press(until: { question.exists })
    try await question.buttons["Sign out"].press(until: { app.buttons["Sign in"].exists })
  }
}
