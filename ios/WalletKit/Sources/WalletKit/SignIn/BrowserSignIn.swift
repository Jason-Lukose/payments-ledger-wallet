import Foundation

/// Shows the sign-in page and returns the address that it finally sends the app to. Tests replace
/// it, because the real one is a sheet that belongs to iOS.
@MainActor
public protocol SignInBrowser {
  /// Throws `SignInError.cancelled` if the person closes the sheet.
  func open(_ page: URL, callbackScheme: String) async throws -> URL
}

public enum SignInError: Error, Equatable, Sendable {
  /// The person closed the sheet. Not worth a message.
  case cancelled
  /// Keycloak can't be reached.
  case noAnswer
  /// The answer belongs to another sign-in, or to none. Someone may be trying to sign this phone
  /// in to their own account.
  case wrongState
  /// Keycloak said no, or something answered that isn't Keycloak.
  case failed
}

/// The authorization code flow with PKCE: the password is only typed into Keycloak's own page, and
/// the app gets a code that it exchanges for tokens.
struct BrowserSignIn {
  let server: SignInServer
  let browser: any SignInBrowser

  @MainActor
  func run() async throws -> Tokens {
    let state = randomText()
    let pkce = PKCE()
    let page = server.signInPage(state: state, challenge: pkce.challenge)
    let callback = try await browser.open(page, callbackScheme: SignInServer.callbackScheme)
    let code = try Self.code(in: callback, state: state)
    do {
      return try await server.tokens(forCode: code, verifier: pkce.verifier)
    } catch TokenError.notSent, TokenError.noAnswer {
      throw SignInError.noAnswer
    } catch {
      throw SignInError.failed
    }
  }

  /// `state` is checked first. Until it matches, nothing else in the address can be believed.
  static func code(in callback: URL, state: String) throws(SignInError) -> String {
    guard let parts = URLComponents(url: callback, resolvingAgainstBaseURL: false),
      parts.scheme == SignInServer.callbackScheme, parts.host == nil,
      parts.path == "/oauth/callback"
    else { throw .failed }

    /// Nil if it is missing, empty, or there more than once.
    func only(_ name: String) -> String? {
      let values = (parts.queryItems ?? []).filter { $0.name == name }.map(\.value)
      guard values.count == 1, let value = values[0], !value.isEmpty else { return nil }
      return value
    }

    // Byte by byte: `==` on strings also accepts characters that only look the same.
    guard let answered = only("state"), answered.utf8.elementsEqual(state.utf8) else {
      throw .wrongState
    }
    guard only("error") == nil, let code = only("code") else { throw .failed }
    return code
  }
}
