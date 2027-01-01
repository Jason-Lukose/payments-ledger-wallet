import Testing
import XCUIAutomation

// With Xcode 27.3, every element can briefly seem to be missing (see `appears`). A tap or typed
// text is then lost without an error.

extension XCUIElement {
  /// Use this instead of `tap`. `isDone` must look for something that appears: what should go away can
  /// briefly seem gone. If a tap did arrive and the app did nothing, a second one can hide that. So
  /// the tests of the models check what the first tap does, and these count the payments.
  func press(twice: Bool = false, until isDone: () -> Bool) async throws {
    try #require(await appears(), "Nothing to press: \(self)")
    for _ in 0..<5 {
      // An element that moves during the tap is recorded as a failure. Here only the effect counts.
      withKnownIssue("It moved during the tap", isIntermittent: true) {
        if exists { twice ? doubleTap() : tap() }
      }
      if try await eventually(within: .seconds(10), isDone) { return }
    }
    Issue.record("Pressing \(self) did nothing")
  }

  /// Types into an empty field, and looks whether all of it arrived.
  func enter(_ text: String) async throws {
    let app = XCUIApplication()
    let isFocused = { self.exists && self.value(forKey: "hasKeyboardFocus") as? Bool == true }
    for _ in 0..<5 {
      // Most screens choose the field themselves, and a tap while it still moves would be an error.
      if try await !eventually(within: .seconds(3), isFocused) {
        try await press(until: isFocused)
      }
      _ = await app.keyboards.firstMatch.appears(within: .seconds(5))
      // Into whatever has the keyboard, also because of that.
      app.typeText(text)
      if try await eventually(within: .seconds(5), { exists && value as? String == text }) {
        return
      }
      // More than was typed does no harm.
      app.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: text.count))
    }
    Issue.record("Typing into \(self) kept losing text")
  }

  /// Afterwards, also check something that must be there.
  func disappears(within limit: Duration = .seconds(60)) async -> Bool {
    let clock = ContinuousClock()
    let end = clock.now + limit
    while exists {
      guard clock.now < end else { return false }
      do { try await clock.sleep(for: .milliseconds(100)) } catch { return false }
    }
    return true
  }
}
