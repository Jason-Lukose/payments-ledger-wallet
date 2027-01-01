import Foundation
import Testing
import XCUIAutomation

/// Sending money, as a person does it. What matters most: the app never claims to know a result that
/// it doesn't know, and nothing a person taps pays twice.
@MainActor
@Suite(.serialized)
struct SendScreenTests {

  // MARK: - Steps

  /// Opens the sheet, with the form or with an unfinished payment.
  private func open(_ test: ScreenTest) async throws {
    let sheet = test.app.navigationBars.matching(
      NSPredicate(format: "identifier IN {'Send', 'Payment'}"))
    try await tap(test.app.buttons["Send"], until: { sheet.firstMatch.exists })
  }

  private func find(_ username: String, _ test: ScreenTest) async throws {
    try await type(username, into: test.app.textFields["Username"])
    test.app.buttons["Find"].tap()
  }

  /// While something is still moving, iOS sometimes loses a tap. Then this taps again. Never used for
  /// the button that sends money.
  private func tap(_ button: XCUIElement, until isDone: () -> Bool) async throws {
    try #require(try await button.appears())
    for _ in 0..<5 {
      if button.exists { button.tap() }
      if try await eventually(within: .seconds(5), isDone) { return }
    }
    Issue.record("Tapping \(button) did nothing")
  }

  /// It loses letters too, while the keyboard appears.
  private func type(_ text: String, into field: XCUIElement) async throws {
    try #require(try await field.appears())
    for _ in 0..<5 {
      field.tap()
      field.typeText(text)
      if try await eventually(within: .seconds(2), { field.value as? String == text }) { return }
      let typed = (field.value as? String ?? "").count
      field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: typed))
    }
    Issue.record("Typing into \(field) kept losing letters")
  }

  /// Goes to the review step, and returns its Send button.
  private func review(
    _ amount: String, for username: String = "bob", _ test: ScreenTest
  ) async throws -> XCUIElement {
    try await open(test)
    try await find(username, test)
    try #require(try await shows("@bob", test))
    try await type(amount, into: test.app.textFields["Amount"])
    let confirm = test.app.buttons["Send $\(amount)"]
    try await tap(test.app.buttons["Review"], until: { confirm.exists })
    return confirm
  }

  /// A part of the text is enough: a row is read as one, such as "To, Bob Example".
  private func text(_ part: String, _ test: ScreenTest) -> XCUIElement {
    test.app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", part)).firstMatch
  }

  /// Whether it is there now.
  private func has(_ part: String, _ test: ScreenTest) -> Bool { text(part, test).exists }

  /// Whether it is there, or appears soon.
  private func shows(_ part: String, _ test: ScreenTest) async throws -> Bool {
    try await text(part, test).appears()
  }

  /// The server gets requests, but answers none of them until the returned function is called.
  private func stopAnswering(_ server: FakeLedger) async -> () -> Void {
    let goOn = DispatchSemaphore(value: 0)
    await withCheckedContinuation { stopped in
      DispatchQueue.global().async {
        // Nothing else gets to the ledger while this runs.
        server.with { _ in
          stopped.resume()
          goOn.wait()
        }
      }
    }
    return { goOn.signal() }
  }

  // MARK: - Results

  @Test func aPaymentIsReviewedSentAndDone() async throws {
    let test = try await ScreenTest()
    let confirm = try await review("12.50", for: "@bob", test)
    #expect(has("Bob Example", test))
    #expect(has("@bob", test))
    #expect(has("$12.50", test))
    #expect(test.server.with { $0.payments }.isEmpty)
    confirm.tap()

    #expect(try await shows("The payment went through.", test))
    #expect(has("$12.50", test))
    #expect(has("Bob Example", test))
    let payments = test.server.with { $0.payments }
    #expect(payments.map(\.username) == ["bob"])
    #expect(payments.map(\.amountMinor) == [12_50])

    // Done closes the sheet, and the result is gone from Home too.
    test.app.buttons["Done"].firstMatch.tap()
    #expect(try await test.app.navigationBars["Payment"].disappears())
    #expect(try await test.app.buttons["Send"].appears())
    #expect(!has("The payment went through.", test))
  }

  @Test func notEnoughMoneyIsSaidByTheServer() async throws {
    let test = try await ScreenTest(FakeLedger { $0.availableMinor = 5_00 })
    try await review("20.00", test).tap()
    #expect(try await shows("Not sent", test))
    #expect(has("You don't have enough money for this payment. No money moved.", test))
    #expect(test.server.with { $0.payments }.isEmpty)
  }

  @Test func nothingIsClaimedBeforeTheServerAnswers() async throws {
    let test = try await ScreenTest()
    let confirm = try await review("5.00", test)
    let goOn = await stopAnswering(test.server)
    confirm.tap()

    let isSending = try await shows("Sending…", test)
    let claimsSuccess = has("Sent", test)
    let canBeCancelled = test.app.buttons["Cancel"].exists || test.app.buttons["Done"].exists
    goOn()
    #expect(isSending)
    #expect(!claimsSuccess)
    #expect(!canBeCancelled)
    #expect(try await shows("The payment went through.", test))
  }

  @Test func aLostAnswerIsCheckedAndThenDone() async throws {
    // Three, so that "Checking" stays long enough to be seen.
    let test = try await ScreenTest(
      FakeLedger { $0.faults = [.loseAnswer, .loseAnswer, .loseAnswer] })
    try await review("5.00", test).tap()

    #expect(try await shows("We don't know yet whether this payment went through.", test))
    #expect(!has("Not sent", test))
    #expect(!has("Sent", test))
    #expect(!test.app.buttons["Cancel"].exists)
    #expect(try await shows("The payment went through.", test))
    expectOnePayment(test)
  }

  @Test func aPaymentSurvivesKillingTheApp() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 50) })
    try await review("5.00", test).tap()
    #expect(try await shows("Checking…", test))

    test.restart()
    // Send shows that payment and not a new form.
    try await open(test)
    #expect(try await test.app.navigationBars["Payment"].appears())
    #expect(try await shows("Checking…", test))
    #expect(!test.app.textFields["Username"].exists)

    // Closing changes nothing: Home still shows it, and it still ends.
    test.app.buttons["Close"].tap()
    #expect(try await test.app.navigationBars["Payment"].disappears())
    #expect(try await shows("Checking…", test))
    test.server.with { $0.faults = [] }
    #expect(try await shows("The payment went through.", test))
    expectOnePayment(test)
  }

  /// The fake server carries out every attempt whose key is new, and only then loses the answer. So
  /// several attempts and one payment mean that all of them had the same key.
  private func expectOnePayment(_ test: ScreenTest) {
    let (payments, requests) = test.server.with { ($0.payments, $0.requests) }
    #expect(payments.count == 1)
    #expect(requests.filter { $0 == "POST /v1/transfers" }.count > 1)
  }

  // MARK: - Nothing sent

  @Test func peopleWhoCannotBePaidAreExplained() async throws {
    let test = try await ScreenTest()
    try await open(test)
    try await find("nobody", test)
    #expect(try await shows("There is nobody with this username.", test))
    let field = test.app.textFields["Username"]
    field.tap()
    field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 10))
    try await find("alice", test)
    #expect(try await shows("You can't send money to yourself.", test))
    test.app.buttons["Review"].tap()
    #expect(!test.app.navigationBars["Review"].exists)
  }

  /// The simulator asks for a passcode even though it has none, so a phone without one is only
  /// tested in `SendModelTests`.
  @Test func aboveTheLimitNothingIsSentWithoutThePasscode() async throws {
    let test = try await ScreenTest()
    let confirm = try await review("50.01", test)
    #expect(has("You'll be asked for Face ID or your passcode", test))
    confirm.tap()
    // The question belongs to iOS, not to the app.
    let question = XCUIApplication(bundleIdentifier: "com.apple.LocalAuthenticationUIService")
    let cancel = question.buttons["Cancel"]
    try await tap(cancel, until: { !cancel.exists })

    #expect(try await shows("Not confirmed. Nothing was sent.", test))
    #expect(!test.server.with { $0.requests }.contains("POST /v1/transfers"))
    // They can try again, or go back and change the amount.
    #expect(confirm.isEnabled)
    #expect(test.app.navigationBars["Review"].buttons.firstMatch.isHittable)
  }

  @Test func twoQuickTapsAreOnePayment() async throws {
    let test = try await ScreenTest()
    try await review("5.00", test).doubleTap()
    #expect(try await shows("The payment went through.", test))
    #expect(test.server.with { $0.payments }.count == 1)
  }
}

extension XCUIElement {
  /// An unfinished payment is tried again after 30 seconds at the latest, so a result can take that
  /// long.
  fileprivate func appears() async throws -> Bool {
    try await eventually(within: .seconds(45)) { exists }
  }
  fileprivate func disappears() async throws -> Bool {
    try await eventually(within: .seconds(45)) { !exists }
  }
}

/// Looks again and again, and lets the main thread go in between. `waitForExistence` holds on to it.
/// In an `async` test that sometimes makes it give up at once, or even stops the test runner.
@MainActor
private func eventually(
  within time: Duration, _ condition: () -> Bool
) async throws -> Bool {
  let clock = ContinuousClock()
  let end = clock.now + time
  while !condition() {
    guard clock.now < end else { return false }
    try await Task.sleep(for: .milliseconds(100))
  }
  return true
}
