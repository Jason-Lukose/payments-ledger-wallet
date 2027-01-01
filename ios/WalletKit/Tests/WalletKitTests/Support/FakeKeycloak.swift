import Foundation
import Synchronization

@testable import WalletKit

/// Stands in for Keycloak and for `GET /v1/me`. As with the real one, a refresh token works once,
/// and signing out ends every token of that sign-in.
final class FakeKeycloak: Transport {
  enum Fault {
    /// The request never arrives.
    case unreachable(URLError.Code)
    /// Keycloak carries out the request, but its answer is lost.
    case lostAnswer(URLError.Code)
    case answer(Int, String)
  }

  struct Request {
    let endpoint: String
    let form: [String: String]
    let request: URLRequest
  }

  private struct State {
    var requests: [Request] = []
    var issued = 0
    var refreshTokens: Set<String> = []
    /// Whose each one is.
    var accessTokens: [String: User] = [:]
    var user = User(username: "alice")
    var answersCancelled: Set<String> = []
    var faults: [String: Fault] = [:]
    var gates: [String: Gate] = [:]
  }

  private let state = Mutex(State())
  private let now: @Sendable () -> Date

  init(now: @escaping @Sendable () -> Date = { Date(timeIntervalSince1970: 0) }) {
    self.now = now
  }

  // MARK: - For tests

  func requests(to endpoint: String) -> [Request] {
    state.withLock { $0.requests.filter { $0.endpoint == endpoint } }
  }

  /// The next request to this endpoint goes wrong.
  func fail(_ endpoint: String, _ fault: Fault) {
    state.withLock { $0.faults[endpoint] = fault }
  }

  /// Whoever types their password from now on.
  func signInAs(_ user: User) { state.withLock { $0.user = user } }

  /// Whose token this is, if the API would accept it.
  func user(of token: String) -> User? { state.withLock { $0.accessTokens[token] } }

  /// Requests to this endpoint wait until the test opens the gate.
  func hold(_ endpoint: String, evenIfCancelled: Bool = false) -> Gate {
    let gate = Gate(ignoresCancellation: evenIfCancelled)
    state.withLock {
      $0.gates[endpoint] = gate
      if evenIfCancelled { $0.answersCancelled.insert(endpoint) }
    }
    return gate
  }

  /// The API refuses all access tokens from before.
  func expireAccessTokens() {
    state.withLock { $0.accessTokens = [:] }
  }

  func endAllSessions() {
    state.withLock { $0.refreshTokens = [] }
  }

  /// "access-1" and "refresh-1", then "access-2" and "refresh-2", and so on.
  func issueTokens() -> Tokens {
    let number = state.withLock { Self.issue(&$0) }
    return Tokens(
      accessToken: "access-\(number)", accessTokenExpiry: now().addingTimeInterval(300),
      refreshToken: "refresh-\(number)")
  }

  // MARK: - The server

  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    let endpoint = request.url?.lastPathComponent ?? ""
    let form = Self.form(request)
    let (fault, gate) = state.withLock { state in
      state.requests.append(Request(endpoint: endpoint, form: form, request: request))
      return (state.faults.removeValue(forKey: endpoint), state.gates[endpoint])
    }
    await gate?.pass()
    // As URLSession does.
    if Task.isCancelled, !state.withLock({ $0.answersCancelled.contains(endpoint) }) {
      throw URLError(.cancelled)
    }

    switch fault {
    case .unreachable(let code): throw URLError(code)
    case .lostAnswer(let code):
      _ = answer(endpoint, form, request)
      throw URLError(code)
    case .answer(let status, let body): return try Self.response(request, status, body)
    case nil:
      let (status, body) = answer(endpoint, form, request)
      return try Self.response(request, status, body)
    }
  }

  private func answer(
    _ endpoint: String, _ form: [String: String], _ request: URLRequest
  ) -> (Int, String) {
    state.withLock { state in
      switch endpoint {
      case "token":
        if form["grant_type"] == "refresh_token",
          state.refreshTokens.remove(form["refresh_token"] ?? "") == nil
        {
          return (400, #"{"error": "invalid_grant", "error_description": "d"}"#)
        }
        let number = Self.issue(&state)
        return (
          200,
          """
          {"access_token": "access-\(number)", "refresh_token": "refresh-\(number)",
           "expires_in": 300, "id_token": "ignored"}
          """
        )
      case "logout":
        state.refreshTokens = []
        return (204, "")
      case "me":
        let header = request.value(forHTTPHeaderField: "Authorization") ?? ""
        guard let user = state.accessTokens[String(header.dropFirst("Bearer ".count))] else {
          return (401, "")
        }
        return (
          200,
          """
          {"accountId": "\(user.account)", "currency": "USD", "username": "\(user.username)",
           "displayName": "\(user.username.capitalized) Example"}
          """
        )
      default: return (404, "")
      }
    }
  }

  private static func issue(_ state: inout State) -> Int {
    state.issued += 1
    state.accessTokens["access-\(state.issued)"] = state.user
    state.refreshTokens.insert("refresh-\(state.issued)")
    return state.issued
  }

  private static func form(_ request: URLRequest) -> [String: String] {
    var parts = URLComponents()
    parts.percentEncodedQuery = request.httpBody.map { String(decoding: $0, as: UTF8.self) }
    let items = (parts.queryItems ?? []).map { ($0.name, $0.value ?? "") }
    return Dictionary(items) { first, _ in first }
  }

  private static func response(
    _ request: URLRequest, _ status: Int, _ body: String
  ) throws -> (Data, HTTPURLResponse) {
    guard let url = request.url,
      let response = HTTPURLResponse(
        url: url, statusCode: status, httpVersion: nil, headerFields: nil)
    else { throw URLError(.badURL) }
    return (Data(body.utf8), response)
  }
}

/// Stops requests until the test lets them through, so that no test needs to sleep.
final class Gate: Sendable {
  private struct State {
    var isOpen = false
    var arrived = false
    var held: [UUID: CheckedContinuation<Void, Never>] = [:]
    var watchers: [CheckedContinuation<Void, Never>] = []
  }

  private let state = Mutex(State())
  private let ignoresCancellation: Bool

  init(ignoresCancellation: Bool = false) { self.ignoresCancellation = ignoresCancellation }

  /// Returns early if the app cancels the request, as with a real one.
  func pass() async {
    let id = UUID()
    await withTaskCancellationHandler {
      await wait(id)
    } onCancel: {
      if !ignoresCancellation {
        state.withLock { $0.held.removeValue(forKey: id) }?.resume()
      }
    }
  }

  private func wait(_ id: UUID) async {
    await withCheckedContinuation { continuation in
      let ready = state.withLock { state in
        var ready = state.watchers
        state.watchers = []
        state.arrived = true
        if state.isOpen || (Task.isCancelled && !ignoresCancellation) {
          ready.append(continuation)
        } else {
          state.held[id] = continuation
        }
        return ready
      }
      ready.forEach { $0.resume() }
    }
  }

  /// Returns once a request is waiting, or when the test runs out of time.
  func arrival() async {
    await withTaskCancellationHandler {
      await withCheckedContinuation { continuation in
        let arrived = state.withLock { state in
          if !state.arrived { state.watchers.append(continuation) }
          return state.arrived
        }
        if arrived { continuation.resume() }
      }
    } onCancel: {
      let watchers = state.withLock { state in
        defer { state.watchers = [] }
        return state.watchers
      }
      watchers.forEach { $0.resume() }
    }
  }

  func open() {
    let held = state.withLock { state in
      defer { state.held = [:] }
      state.isOpen = true
      return state.held
    }
    held.values.forEach { $0.resume() }
  }
}

/// A clock that only the test moves.
final class FakeClock: Sendable {
  private let time = Mutex(Date(timeIntervalSince1970: 0))

  @Sendable func now() -> Date { time.withLock { $0 } }
  func advance(seconds: Int) {
    time.withLock { $0 += TimeInterval(seconds) }
  }
}
