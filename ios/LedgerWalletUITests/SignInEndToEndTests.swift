import Foundation
import Testing
import XCUIAutomation

/// Signs in through the real browser sheet and a real Keycloak. `make ios-e2e` starts the backend
/// and passes its addresses and the demo password in the environment.
@MainActor
@Suite(
  .enabled(
    if: ProcessInfo.processInfo.environment["E2E_API_URL"] != nil,
    "Needs the real backend. Run make ios-e2e"))
struct SignInEndToEndTests {

  private func setting(_ name: String) throws -> String {
    try #require(ProcessInfo.processInfo.environment[name], "\(name) is not set")
  }

  /// While its keyboard is still appearing, iOS sometimes loses letters. Then this starts again.
  private func type(_ text: String, into field: XCUIElement) throws {
    for _ in 0..<3 {
      field.typeText(text)
      let typed = field.value as? String ?? ""
      // A password field only shows how many characters it has.
      if typed == text || (field.elementType == .secureTextField && typed.count == text.count) {
        return
      }
      field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: typed.count))
    }
    Issue.record("Typing into \(field.label) kept losing letters")
  }

  @Test func signInSignOutAndBeAskedForThePasswordAgain() async throws {
    let app = XCUIApplication()
    // Start signed out, whatever an earlier test left behind.
    app.launchArguments = ["-signedIn", "NO"]
    app.launchEnvironment = [
      "LEDGER_WALLET_APIURL": try setting("E2E_API_URL"),
      "LEDGER_WALLET_SignInURL": try setting("E2E_SIGN_IN_URL"),
    ]
    app.launch()

    let signIn = app.buttons["Sign in"]
    try #require(await signIn.appears(within: .seconds(20)))
    signIn.tap()

    // The page is Keycloak's, inside the sheet.
    let page = app.webViews.firstMatch
    let username = page.textFields.firstMatch
    let password = page.secureTextFields.firstMatch
    try #require(await username.appears(within: .seconds(60)), "Keycloak's page did not open")
    // A tap is lost while the sheet is still moving.
    let keyboard = app.keyboards.firstMatch
    for _ in 0..<5 where !keyboard.exists {
      username.tap()
      _ = await keyboard.appears(within: .seconds(5))
    }
    try type("alice", into: username)
    // The keyboard covers the password field, so go there with the Tab key.
    username.typeText("\t")
    try type(try setting("E2E_ALICE_PASSWORD"), into: password)
    password.typeText("\n")

    let settings = app.tabBars.buttons["Settings"]
    try #require(await settings.appears(within: .seconds(30)))
    settings.tap()
    try #require(await app.staticTexts["Signed in as Alice Example"].appears(within: .seconds(10)))

    app.buttons["Sign out"].tap()
    try #require(await signIn.appears(within: .seconds(10)))
    #expect(!app.staticTexts["Signed in as Alice Example"].exists)

    // Nobody can continue as Alice without the password.
    signIn.tap()
    #expect(await password.appears(within: .seconds(60)))
    #expect(username.value as? String != "alice")
  }
}
