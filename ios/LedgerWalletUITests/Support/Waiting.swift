import XCUIAutomation

extension XCUIElement {
  /// Use this instead of `waitForExistence`. With Xcode 27.3 and Swift Testing, that one doesn't
  /// wait at all in every second test of a run: it looks once and returns false.
  func appears(within limit: Duration = .seconds(20)) async -> Bool {
    let clock = ContinuousClock()
    let end = clock.now + limit
    while !exists {
      guard clock.now < end else { return false }
      // Only the time between two looks. Cancelled means that the test is over.
      do { try await clock.sleep(for: .milliseconds(100)) } catch { return false }
    }
    return true
  }
}
