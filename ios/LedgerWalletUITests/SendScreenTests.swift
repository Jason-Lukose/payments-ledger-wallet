import Foundation
import Testing
import XCUIAutomation

/// Sending money, as a person does it. What matters most: the app never claims to know a result that
/// it doesn't know, and nothing a person taps pays twice.
@MainActor
@Suite(.serialized)
struct SendScreenTests {

  // MARK: - Steps

  /// Opens the sheet.
  private func open(_ test: ScreenTest) async throws {
    let sheet = test.app.navigationBars["Send"]
    try await test.app.buttons["Send"].press(until: { sheet.exists })
  }

  private func find(_ username: String, answer: String, _ test: ScreenTest) async throws {
    try await test.app.textFields["Username"].enter(username)
    try await test.app.buttons["Find"].press(until: { has(answer, test) })
  }

  /// Goes to the review step, and returns its Send button.
  private func review(
    _ amount: String, for username: String = "bob", _ test: ScreenTest
  ) async throws -> XCUIElement {
    try await open(test)
    try await find(username, answer: "@bob", test)
    try await test.app.textFields["Amount"].enter(amount)
    let confirm = test.app.buttons["Send $\(amount)"]
    try await test.app.buttons["Review"].press(until: { confirm.exists })
    // While the keyboard slides away, the button moves, and a tap can miss it.
    #expect(await test.app.keyboards.firstMatch.disappears())
    return confirm
  }

  /// The sheet then shows the payment.
  private func send(_ confirm: XCUIElement, twice: Bool = false, _ test: ScreenTest) async throws {
    let payment = test.app.navigationBars["Payment"]
    try await confirm.press(twice: twice, until: { payment.exists })
  }

  /// A part of the text is enough: a row is read as one, such as "To, Bob Example".
  private func text(_ part: String, _ test: ScreenTest) -> XCUIElement {
    test.app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", part)).firstMatch
  }

  /// Whether it is there now.
  private func has(_ part: String, _ test: ScreenTest) -> Bool { text(part, test).exists }

  /// Whether it is there, or appears soon. An unfinished payment is tried again after 30 seconds at
  /// the latest, so a result can take that long.
  private func shows(_ part: String, _ test: ScreenTest) async -> Bool {
    await text(part, test).appears(within: .seconds(45))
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
    #expect(await shows("Bob Example", test))
    #expect(await shows("@bob", test))
    #expect(await shows("$12.50", test))
    #expect(test.server.with { $0.payments }.isEmpty)
    try await send(confirm, test)

    #expect(await shows("The payment went through.", test))
    #expect(await shows("$12.50", test))
    #expect(await shows("Bob Example", test))
    let payments = test.server.with { $0.payments }
    #expect(payments.map(\.username) == ["bob"])
    #expect(payments.map(\.amountMinor) == [12_50])

    // Done closes the sheet, and the result is gone from Home too.
    let home = test.app.navigationBars["Home"]
    try await test.app.buttons["Done"].firstMatch.press(until: { home.exists && home.isHittable })
    #expect(await test.app.navigationBars["Payment"].disappears())
    #expect(await test.app.buttons["Send"].appears())
    #expect(!has("The payment went through.", test))
  }

  @Test func notEnoughMoneyIsSaidByTheServer() async throws {
    let test = try await ScreenTest(FakeLedger { $0.availableMinor = 5_00 })
    try await send(review("20.00", test), test)
    #expect(await shows("Not sent", test))
    #expect(await shows("You don't have enough money for this payment. No money moved.", test))
    #expect(test.server.with { $0.payments }.isEmpty)
  }

  @Test func nothingIsClaimedBeforeTheServerAnswers() async throws {
    let test = try await ScreenTest()
    let confirm = try await review("5.00", test)
    let goOn = await stopAnswering(test.server)
    try await send(confirm, test)

    let isSending = await shows("Sending…", test)
    let claimsSuccess = has("The payment went through.", test)
    let canBeCancelled = test.app.buttons["Cancel"].exists || test.app.buttons["Done"].exists
    goOn()
    #expect(isSending)
    #expect(!claimsSuccess)
    #expect(!canBeCancelled)
    #expect(await shows("The payment went through.", test))
  }

  @Test func aLostAnswerIsCheckedAndThenDone() async throws {
    // Three, so that "Checking" stays long enough to be seen.
    let test = try await ScreenTest(
      FakeLedger { $0.faults = [.loseAnswer, .loseAnswer, .loseAnswer] })
    try await send(review("5.00", test), test)

    #expect(await shows("We don't know yet whether this payment went through.", test))
    #expect(!has("Not sent", test))
    // Not "Sent": a row of activity behind the sheet may already say that, from the server's record.
    #expect(!has("The payment went through.", test))
    #expect(!test.app.buttons["Cancel"].exists)
    #expect(await shows("The payment went through.", test))
    expectOnePayment(test)
  }

  @Test func aPaymentSurvivesKillingTheApp() async throws {
    let test = try await ScreenTest(
      FakeLedger { $0.faults = Array(repeating: .loseAnswer, count: 50) })
    try await send(review("5.00", test), test)
    #expect(await shows("Checking…", test))

    test.restart()
    // Home shows that payment, and doesn't let the person start another.
    #expect(await shows("Checking…", test))
    #expect(!test.app.buttons["Send"].isEnabled)
    test.server.with { $0.faults = [] }
    #expect(await shows("The payment went through.", test))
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
    try await find("nobody", answer: "There is nobody with this username.", test)
    test.app.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 10))
    try await find("alice", answer: "You can't send money to yourself.", test)
    test.app.buttons["Review"].tap()
    #expect(await !test.app.navigationBars["Review"].appears(within: .seconds(3)))
  }

  /// The simulator asks for a passcode even though it has none, so a phone without one is only
  /// tested in `SendModelTests`.
  @Test func aboveTheLimitNothingIsSentWithoutThePasscode() async throws {
    let test = try await ScreenTest()
    let confirm = try await review("50.01", test)
    #expect(await shows("You'll be asked for Face ID or your passcode", test))
    // The question belongs to iOS, not to the app.
    let question = XCUIApplication(bundleIdentifier: "com.apple.LocalAuthenticationUIService")
    let cancel = question.buttons["Cancel"]
    try await confirm.press(until: { cancel.exists })
    // Not until `cancel` is gone: it can briefly seem so without having been tapped.
    try await cancel.press(until: { has("Not confirmed. Nothing was sent.", test) })

    #expect(await shows("Not confirmed. Nothing was sent.", test))
    #expect(!test.server.with { $0.requests }.contains("POST /v1/transfers"))
    // They can try again, or go back and change the amount.
    #expect(try await eventually { confirm.isEnabled })
    #expect(test.app.navigationBars["Review"].buttons.firstMatch.isHittable)
  }

  @Test func twoQuickTapsAreOnePayment() async throws {
    let test = try await ScreenTest()
    try await send(review("5.00", test), twice: true, test)
    #expect(await shows("The payment went through.", test))
    #expect(test.server.with { $0.payments }.count == 1)
  }
}
