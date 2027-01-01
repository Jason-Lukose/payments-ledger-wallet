import Testing
import XCUIAutomation

@MainActor
@Test func theAppOpens() async {
  let app = XCUIApplication()
  // Start signed out, whatever an earlier test left behind.
  app.launchArguments = ["-signedIn", "NO"]
  app.launch()
  #expect(await app.buttons["Sign in"].appears())
}
