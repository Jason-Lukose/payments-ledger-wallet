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
    app.launch()
  }

  /// Kills the app and opens it again, with the same storage.
  func restart() {
    app.terminate()
    app.launch()
  }
}
