import Testing
import XCUIAutomation

@MainActor
@Suite(.serialized)
struct HomeScreenTests {
  @Test func showsTheBalance() async throws {
    let test = try await ScreenTest()
    #expect(test.app.staticTexts["$250.00"].waitForExistence(timeout: 20))
  }
}
