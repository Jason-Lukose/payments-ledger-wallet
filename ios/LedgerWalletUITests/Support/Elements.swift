import Testing
import XCUIAutomation

// With Xcode 27.3, every element can briefly seem to be missing (see `appears`). A tap or typed
// text is then lost without an error.

extension XCUIElement {
  /// Use this instead of `tap` after anything else was touched.
  func press() async throws {
    try #require(await appears(), "Nothing to press: \(self)")
    tap()
  }

  /// Types into an empty field, and looks whether all of it arrived.
  func enter(_ text: String) async throws {
    try await press()
    for _ in 0..<5 {
      typeText(text)
      _ = await appears()
      let typed = value as? String ?? ""
      if typed == text { return }
      typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: typed.count))
    }
    Issue.record("Typing into \(self) kept losing text")
  }

  /// Afterwards, also check something that must be there.
  func disappears(within limit: Duration = .seconds(20)) async -> Bool {
    let clock = ContinuousClock()
    let end = clock.now + limit
    while exists {
      guard clock.now < end else { return false }
      do { try await clock.sleep(for: .milliseconds(100)) } catch { return false }
    }
    return true
  }
}
