import Foundation
import XCUIAutomation

/// The app, started signed in to a fake server of this test.
@MainActor
struct ScreenTest {
  let server: FakeLedger
  let app = XCUIApplication()

  init(_ server: FakeLedger = FakeLedger()) async throws {
    self.server = server
    let address = try await server.start()
    app.launchEnvironment = [
      "LEDGER_WALLET_APIURL": address, "LEDGER_WALLET_SignInURL": address,
      "LEDGER_WALLET_ScreenTest": UUID().uuidString,
    ]
    try await launch()
  }

  /// Kills the app and opens it again, with the same storage.
  func restart() async throws {
    app.terminate()
    try await launch()
  }

  private func launch() async throws {
    app.launch()
    _ = await wait { app.state == .runningForeground && app.windows.firstMatch.exists }
  }

  /// Use this and not `waitForExistence`. A test runs on the main queue, and while it keeps that
  /// queue busy, iOS can't report there that the app is running. Then `waitForExistence` sometimes
  /// gives up at once. This one suspends between two looks, so the reports arrive.
  func wait(_ limit: Duration = .seconds(30), until condition: () -> Bool) async -> Bool {
    let end = ContinuousClock.now + limit
    while !condition() {
      guard ContinuousClock.now < end else { return false }
      try? await Task.sleep(for: .milliseconds(100))
    }
    return true
  }
}
