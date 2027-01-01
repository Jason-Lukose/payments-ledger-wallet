import Foundation

/// Why Keycloak gave no tokens.
enum TokenError: Error, Equatable {
  /// The request never left the phone, so whatever it carried is still unused.
  case notSent
  /// The connection was lost or too slow. Keycloak may have carried out the request.
  case noAnswer
  /// Keycloak says that the code or refresh token is no longer valid.
  case invalidGrant
  /// Anything else, such as a server fault or a page from a hotel's Wi-Fi.
  case unreadable(status: Int)
}

/// The requests of a sign-in, in the form that Keycloak expects them.
public struct SignInServer: Sendable {

  static let clientID = "ledger-wallet"
  static let callbackScheme = "com.ledgerwallet.app"
  static let callback = "com.ledgerwallet.app:/oauth/callback"

  private let endpoints: URL
  private let transport: any Transport
  private let now: @Sendable () -> Date

  /// `issuer` is the address of the realm, such as `https://host/realms/ledger`.
  public init(
    issuer: URL, transport: any Transport, now: @escaping @Sendable () -> Date = { .now }
  ) {
    self.endpoints = issuer.appending(path: "protocol/openid-connect")
    self.transport = transport
    self.now = now
  }

  /// The page to open in the browser.
  func signInPage(state: String, challenge: String) -> URL {
    endpoints.appending(path: "auth").appending(queryItems: [
      URLQueryItem(name: "response_type", value: "code"),
      URLQueryItem(name: "client_id", value: Self.clientID),
      URLQueryItem(name: "redirect_uri", value: Self.callback),
      URLQueryItem(name: "scope", value: "openid"),
      URLQueryItem(name: "state", value: state),
      URLQueryItem(name: "code_challenge", value: challenge),
      URLQueryItem(name: "code_challenge_method", value: "S256"),
    ])
  }

  func tokens(forCode code: String, verifier: String) async throws(TokenError) -> Tokens {
    try await tokens([
      ("grant_type", "authorization_code"), ("redirect_uri", Self.callback), ("code", code),
      ("code_verifier", verifier),
    ])
  }

  func tokens(forRefreshToken refreshToken: String) async throws(TokenError) -> Tokens {
    try await tokens([("grant_type", "refresh_token"), ("refresh_token", refreshToken)])
  }

  /// Ends the sign-in at Keycloak, so that none of its refresh tokens work any more. Keycloak
  /// accepts a used refresh token here too. Nothing can be done if this fails: the phone has
  /// forgotten the tokens by then, and the sign-in ends by itself within 8 hours.
  func endSession(refreshToken: String) async {
    _ = try? await transport.send(form("logout", [("refresh_token", refreshToken)]))
  }

  // MARK: - Requests

  private func tokens(_ fields: [(String, String)]) async throws(TokenError) -> Tokens {
    let data: Data
    let response: HTTPURLResponse
    do {
      (data, response) = try await transport.send(form("token", fields))
    } catch let error as URLError where Self.neverSent.contains(error.code) {
      throw .notSent
    } catch {
      throw .noAnswer
    }

    struct Failure: Decodable {
      let error: String
    }
    struct Success: Decodable {
      let access_token: String
      let refresh_token: String
      let expires_in: Int
    }
    if response.statusCode == 400,
      let failure = try? JSONDecoder().decode(Failure.self, from: data),
      failure.error == "invalid_grant"
    {
      throw .invalidGrant
    }
    guard response.statusCode == 200,
      let success = try? JSONDecoder().decode(Success.self, from: data),
      !success.access_token.isEmpty, !success.refresh_token.isEmpty
    else { throw .unreadable(status: response.statusCode) }
    return Tokens(
      accessToken: success.access_token,
      accessTokenExpiry: now().addingTimeInterval(TimeInterval(success.expires_in)),
      refreshToken: success.refresh_token)
  }

  /// Failures from before the first byte of a request can be sent.
  private static let neverSent: Set<URLError.Code> = [
    .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff, .cannotFindHost,
    .dnsLookupFailed, .cannotConnectToHost, .secureConnectionFailed, .serverCertificateUntrusted,
    .serverCertificateHasBadDate, .serverCertificateNotYetValid,
    .serverCertificateHasUnknownRoot, .appTransportSecurityRequiresSecureConnection,
  ]

  /// Secrets go in the body. An address may end up in the log of a server or proxy.
  private func form(_ endpoint: String, _ fields: [(String, String)]) -> URLRequest {
    let unreserved = CharacterSet(
      charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
    let body = ([("client_id", Self.clientID)] + fields).map { name, value in
      name + "=" + (value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "")
    }
    var request = URLRequest(url: endpoints.appending(path: endpoint))
    request.httpMethod = "POST"
    request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
    request.httpBody = Data(body.joined(separator: "&").utf8)
    return request
  }
}
