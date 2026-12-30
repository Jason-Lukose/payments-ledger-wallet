import Testing
import XCUIAutomation

@MainActor
@Test func theAppOpens() {
  let app = XCUIApplication()
  app.launch()
  #expect(app.staticTexts["Test Wallet"].waitForExistence(timeout: 10))
}
