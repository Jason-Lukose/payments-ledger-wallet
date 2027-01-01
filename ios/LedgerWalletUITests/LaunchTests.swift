import Testing
import XCUIAutomation

@MainActor
@Test func theAppOpens() {
  let app = XCUIApplication()
  // Start signed out, whatever an earlier test left behind.
  app.launchArguments = ["-signedIn", "NO"]
  app.launch()
  #expect(app.buttons["Sign in"].waitForExistence(timeout: 10))
}
