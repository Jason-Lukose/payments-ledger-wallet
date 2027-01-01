import Foundation
import Synchronization
import Testing

@testable import WalletKit

/// Answers like the browser sheet, with whatever the test makes of the page's address.
@MainActor
final class FakeBrowser: SignInBrowser {
  private(set) var pages: [URL] = []
  private let answer: (_ state: String) throws -> String

  init(answer: @escaping (_ state: String) throws -> String = { "?state=\($0)&code=c" }) {
    self.answer = answer
  }

  func open(_ page: URL, callbackScheme: String) async throws -> URL {
    pages.append(page)
    let address = try answer(page.queryValue("state") ?? "")
    return try #require(
      URL(string: address.hasPrefix("?") ? SignInServer.callback + address : address))
  }
}

extension URL {
  func queryValue(_ name: String) -> String? {
    URLComponents(url: self, resolvingAgainstBaseURL: false)?
      .queryItems?.first { $0.name == name }?.value
  }
}

/// Remembers its values in memory only, so that tests leave no files behind.
final class FakeDefaults: UserDefaults {
  private let values = Mutex<[String: Bool]>([:])

  override func bool(forKey key: String) -> Bool { values.withLock { $0[key] ?? false } }
  override func set(_ value: Bool, forKey key: String) { values.withLock { $0[key] = value } }
}

@MainActor
struct SignInTests {
  let keycloak = FakeKeycloak()

  private func signIn(_ browser: FakeBrowser) async throws -> Tokens {
    let issuer = try #require(URL(string: "http://localhost:1/realms/ledger"))
    return try await BrowserSignIn(
      server: SignInServer(issuer: issuer, transport: keycloak), browser: browser
    ).run()
  }

  @Test func theBrowserGetsTheHashAndKeycloakTheVerifier() async throws {
    let browser = FakeBrowser { "?state=\($0)&iss=i&session_state=s&code=a%2Bb%26c%3Dd" }
    let tokens = try await signIn(browser)
    #expect(tokens.accessToken == "access-1" && tokens.refreshToken == "refresh-1")

    let page = try #require(browser.pages.first)
    #expect(page.path() == "/realms/ledger/protocol/openid-connect/auth")
    #expect(page.queryValue("response_type") == "code")
    #expect(page.queryValue("client_id") == "ledger-wallet")
    #expect(page.queryValue("redirect_uri") == "com.ledgerwallet.app:/oauth/callback")
    #expect(page.queryValue("scope") == "openid")
    #expect(page.queryValue("code_challenge_method") == "S256")

    let sent = try #require(keycloak.requests(to: "token").first)
    #expect(sent.request.httpMethod == "POST")
    #expect(sent.request.url?.query() == nil)
    #expect(sent.form["grant_type"] == "authorization_code")
    #expect(sent.form["code"] == "a+b&c=d")
    #expect(sent.form["redirect_uri"] == "com.ledgerwallet.app:/oauth/callback")
    let verifier = try #require(sent.form["code_verifier"])
    #expect(PKCE(verifier: verifier).challenge == page.queryValue("code_challenge"))
    #expect(!page.absoluteString.contains(verifier))
  }

  /// The example in RFC 7636, appendix B.
  @Test func theChallengeFollowsTheStandard() {
    let pkce = PKCE(verifier: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
    #expect(pkce.challenge == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
  }

  @Test func secretsAreLongAndNeverRepeated() async throws {
    let browser = FakeBrowser()
    for _ in 0..<2 { _ = try await signIn(browser) }

    var secrets = browser.pages.compactMap { $0.queryValue("state") }
    secrets += keycloak.requests(to: "token").compactMap { $0.form["code_verifier"] }
    #expect(Set(secrets).count == 4)
    // 32 bytes in Base64.
    #expect(secrets.allSatisfy { $0.count == 43 })
  }

  @Test(arguments: [
    "?code=c", "?state=&code=c", "?state=other&code=c", "?state=STATE&state=STATE&code=c",
    "?state=STATEx&code=c", "?error=access_denied",
  ])
  func aWrongStateIsRefused(callback: String) async throws {
    let browser = FakeBrowser { callback.replacing("STATE", with: $0) }
    await #expect(throws: SignInError.wrongState) { try await signIn(browser) }
    #expect(keycloak.requests(to: "token").isEmpty)
  }

  @Test func aStateThatOnlyLooksTheSameIsRefused() throws {
    // U+212A, the Kelvin sign. Swift says that it equals "K".
    #expect("\u{212A}" == "K")
    let callback = try #require(URL(string: SignInServer.callback + "?state=%E2%84%AA&code=c"))
    #expect(throws: SignInError.wrongState) {
      try BrowserSignIn.code(in: callback, state: "K")
    }
  }

  @Test(arguments: [
    "?state=STATE&error=access_denied", "?state=STATE&error=login_required&code=c",
    "?state=STATE", "?state=STATE&code=", "?state=STATE&code=c&code=d",
    "https://elsewhere.test/oauth/callback?state=STATE&code=c",
    "com.ledgerwallet.app://host/oauth/callback?state=STATE&code=c",
    "com.ledgerwallet.app:/other?state=STATE&code=c",
  ])
  func anAnswerWithoutAUsableCodeIsRefused(callback: String) async throws {
    let browser = FakeBrowser { callback.replacing("STATE", with: $0) }
    await #expect(throws: SignInError.failed) { try await signIn(browser) }
    #expect(keycloak.requests(to: "token").isEmpty)
  }

  @Test(arguments: [
    (400, #"{"error": "invalid_grant"}"#), (500, ""), (200, "<html>Welcome</html>"), (302, ""),
  ])
  func aFailureOfTheTokenEndpoint(status: Int, body: String) async throws {
    keycloak.fail("token", .answer(status, body))
    await #expect(throws: SignInError.failed) { try await signIn(FakeBrowser()) }
  }

  @Test(arguments: [URLError.Code.notConnectedToInternet, .timedOut])
  func noNetworkAfterTheBrowser(code: URLError.Code) async throws {
    keycloak.fail("token", .unreachable(code))
    await #expect(throws: SignInError.noAnswer) { try await signIn(FakeBrowser()) }
  }

  @Test func printingTokensShowsNothing() {
    let tokens = keycloak.issueTokens()
    var dumped = ""
    dump([tokens], to: &dumped)
    for text in ["\(tokens)", String(reflecting: tokens), dumped] {
      #expect(!text.contains("access-1") && !text.contains("refresh-1"))
    }
  }
}
