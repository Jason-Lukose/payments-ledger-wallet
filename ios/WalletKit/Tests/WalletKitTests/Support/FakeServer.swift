import Foundation
import Synchronization
import WalletKit

struct User: Hashable, Sendable {
  let account = UUID()
  let username: String
  var person: Person { Person(username: username, displayName: username.capitalized) }
}

/// Behaves like the real API where it matters for payments: it checks in the same order, keeps each
/// result under its owner and key, and doesn't keep refusals that come before the key.
final class FakeServer: Transport {

  /// What goes wrong with one request.
  struct Fault: Sendable {
    enum Work: Sendable {
      case now, never
      /// The server is slow. It carries the request out after this time, whoever still listens.
      case later(Duration)
    }
    enum Reply: Sendable {
      case real, lost
      /// Nothing comes until `release()`, or until the app cancels the request.
      case waits
      case problem(Int, String, retryAfter: Int? = nil)
      case text(Int, String)
    }
    var work = Work.now
    var reply = Reply.real

    static let none = Fault()
    static let requestLost = Fault(work: .never, reply: .lost)
    static let answerLost = Fault(reply: .lost)
    static func refused(_ status: Int, _ code: String, retryAfter: Int? = nil) -> Fault {
      Fault(work: .never, reply: .problem(status, code, retryAfter: retryAfter))
    }
  }

  struct Request: Hashable, Sendable {
    let user: UUID
    let key: String
    let path: String
    let username: String?
    let amountMinor: Int64
    let currency: String
  }

  private struct Slot: Hashable {
    let user: UUID
    let key: String
  }

  private struct Result {
    let request: Request
    let status: Int
    let body: String
  }

  private struct State {
    var people: [String: User] = [:]
    var balances: [UUID: Int64] = [:]
    var results: [Slot: Result] = [:]
    var movements: [Request] = []
    var requests: [Request] = []
    var late: [(at: Duration, request: Request)] = []
    var faults: [Fault] = []
    var waiting: [UUID: CheckedContinuation<Void, any Error>] = [:]
    var openRequests = 0
    var mostOpenRequests = 0
    var lateMovements = 0
    var isDown = false
  }

  private let state = Mutex(State())
  private let time: FakeTime
  /// Chooses a fault when none is planned.
  private let chooseFault: Mutex<(@Sendable () -> Fault)?> = Mutex(nil)
  private let whenPaymentArrives: Mutex<(@Sendable (Request) async -> Void)?> = Mutex(nil)

  init(time: FakeTime, people: [User] = [], balance: Int64 = 1_000_000) {
    self.time = time
    people.forEach { signUp($0, balance: balance) }
  }

  // MARK: - For tests

  func signUp(_ user: User, balance: Int64 = 0) {
    state.withLock {
      $0.people[user.username] = user
      $0.balances[user.account] = balance
    }
  }

  func plan(_ faults: Fault...) { state.withLock { $0.faults += faults } }
  func chooseFaults(_ choose: (@Sendable () -> Fault)?) { chooseFault.withLock { $0 = choose } }
  func onPayment(_ action: @escaping @Sendable (Request) async -> Void) {
    whenPaymentArrives.withLock { $0 = action }
  }
  /// Every request fails, also reading.
  func setDown(_ isDown: Bool) { state.withLock { $0.isDown = isDown } }

  /// Every payment that moved money, once for each time that it did.
  var movements: [Request] { state.withLock { $0.movements } }
  /// Every attempt to pay that left the phone.
  var requests: [Request] { state.withLock { $0.requests } }
  /// How many of them came from a request that the phone had given up on.
  var lateMovements: Int { state.withLock { $0.lateMovements } }
  var mostOpenRequests: Int { state.withLock { $0.mostOpenRequests } }
  var isSomeoneWaiting: Bool { state.withLock { !$0.waiting.isEmpty } }
  var nextLate: Duration? { state.withLock { $0.late.map(\.at).min() } }

  func release() {
    state.withLock { state in
      state.waiting.values.forEach { $0.resume() }
      state.waiting = [:]
    }
  }

  /// Carries out the slow requests that are due by then.
  func runLate(until end: Duration) {
    state.withLock { state in
      for late in state.late where late.at <= end {
        let before = state.movements.count
        _ = Self.carryOut(late.request, &state)
        state.lateMovements += state.movements.count - before
      }
      state.late.removeAll { $0.at <= end }
    }
  }

  // MARK: - Requests

  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    guard let url = request.url, let user = user(of: request) else {
      return try answer(request, 401, Self.problem("UNAUTHENTICATED"))
    }
    if state.withLock({ $0.isDown }) { throw URLError(.notConnectedToInternet) }
    guard request.httpMethod == "POST" else {
      return try read(request, url, user)
    }

    let payment = try Self.payment(request, url, user)
    let fault = state.withLock { state in
      state.requests.append(payment)
      state.openRequests += 1
      state.mostOpenRequests = max(state.mostOpenRequests, state.openRequests)
      return state.faults.isEmpty ? nil : state.faults.removeFirst()
    }
    defer { state.withLock { $0.openRequests -= 1 } }
    if let action = whenPaymentArrives.withLock({ $0 }) { await action(payment) }
    return try await handle(
      payment, request, fault ?? chooseFault.withLock { $0 }?() ?? .none)
  }

  private func handle(
    _ payment: Request, _ request: URLRequest, _ fault: Fault
  ) async throws -> (Data, HTTPURLResponse) {
    var result = (status: 503, body: Self.problem("SERVICE_UNAVAILABLE"))
    switch fault.work {
    case .now: result = state.withLock { Self.carryOut(payment, &$0) }
    case .never: break
    case .later(let delay):
      state.withLock { $0.late.append((time.now + delay, payment)) }
    }
    switch fault.reply {
    case .real: return try answer(request, result.status, result.body)
    case .lost: throw URLError(.networkConnectionLost)
    case .waits:
      try await waitForRelease()
      return try answer(request, result.status, result.body)
    case .problem(let status, let code, let retryAfter):
      return try answer(request, status, Self.problem(code), retryAfter: retryAfter)
    case .text(let status, let text): return try answer(request, status, text)
    }
  }

  private func waitForRelease() async throws {
    let id = UUID()
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation {
        (continuation: CheckedContinuation<Void, any Error>) in
        state.withLock { state in
          guard !Task.isCancelled else {
            continuation.resume(throwing: URLError(.cancelled))
            return
          }
          state.waiting[id] = continuation
        }
      }
    } onCancel: {
      state.withLock { $0.waiting.removeValue(forKey: id)?.resume(throwing: URLError(.cancelled)) }
    }
  }

  /// The same order as `TransferController`, `Wallets` and `IdempotentExecutor`.
  private static func carryOut(
    _ request: Request, _ state: inout State
  ) -> (status: Int, body: String) {
    guard request.amountMinor > 0 else { return (400, problem("VALIDATION_FAILED")) }
    guard state.balances[request.user] != nil else { return (422, problem("PROFILE_REQUIRED")) }
    let payee = request.username.flatMap { state.people[$0] }
    if request.username != nil, payee == nil { return (404, problem("RECIPIENT_NOT_FOUND")) }

    let slot = Slot(user: request.user, key: request.key)
    if let result = state.results[slot] {
      return result.request == request
        ? (result.status, result.body) : (422, problem("IDEMPOTENCY_KEY_REUSED"))
    }
    var answer: (status: Int, body: String)
    if request.currency != "USD" {
      answer = (422, problem("CURRENCY_MISMATCH"))
    } else if payee?.account == request.user {
      answer = (422, problem("SAME_ACCOUNT"))
    } else if payee != nil, state.balances[request.user, default: 0] < request.amountMinor {
      answer = (422, problem("INSUFFICIENT_FUNDS"))
    } else {
      answer = (200, receipt(request, payee))
      state.movements.append(request)
      if let payee { state.balances[payee.account, default: 0] += request.amountMinor }
      state.balances[request.user, default: 0] +=
        payee == nil ? request.amountMinor : -request.amountMinor
    }
    state.results[slot] = Result(request: request, status: answer.status, body: answer.body)
    return answer
  }

  private static func receipt(_ request: Request, _ payee: User?) -> String {
    let amount = #""amountMinor": \#(request.amountMinor), "currency": "\#(request.currency)""#
    guard let payee else { return "{\(amount)}" }
    return """
      {"transferId": "\(UUID())", \(amount), "feeMinor": 0, "counterparty":
       {"username": "\(payee.username)", "displayName": "\(payee.person.displayName)"}}
      """
  }

  static func problem(_ code: String) -> String { #"{"code": "\#(code)", "detail": "d"}"# }

  private func user(of request: URLRequest) -> UUID? {
    request.value(forHTTPHeaderField: "Authorization")
      .flatMap { UUID(uuidString: $0.replacingOccurrences(of: "Bearer ", with: "")) }
  }

  private static func payment(_ request: URLRequest, _ url: URL, _ user: UUID) throws -> Request {
    struct Body: Decodable {
      let username: String?
      let amountMinor: Int64
      let currency: String
    }
    let body = try JSONDecoder().decode(Body.self, from: request.httpBody ?? Data())
    return Request(
      user: user, key: request.value(forHTTPHeaderField: "Idempotency-Key") ?? "",
      path: url.path(), username: body.username, amountMinor: body.amountMinor,
      currency: body.currency)
  }

  private func read(
    _ request: URLRequest, _ url: URL, _ user: UUID
  ) throws -> (Data, HTTPURLResponse) {
    guard url.path().contains(user.uuidString) else {
      return try answer(request, 404, Self.problem("ACCOUNT_NOT_FOUND"))
    }
    let balance = state.withLock { $0.balances[user, default: 0] }
    let body =
      url.path().hasSuffix("activity")
      ? """
      {"items": [{"entryId": "\(UUID())", "type": "DEPOSIT", "amountMinor": \(balance),
        "currency": "USD", "createdAt": "2026-12-30T18:00:00.5Z"}]}
      """
      : """
      {"accountId": "\(user)", "currency": "USD", "availableMinor": \(balance), "pendingMinor": 0}
      """
    return try answer(request, 200, body)
  }

  private func answer(
    _ request: URLRequest, _ status: Int, _ body: String, retryAfter: Int? = nil
  ) throws -> (Data, HTTPURLResponse) {
    guard let url = request.url,
      let response = HTTPURLResponse(
        url: url, statusCode: status, httpVersion: nil,
        headerFields: retryAfter.map { ["Retry-After": String($0)] })
    else { throw URLError(.badURL) }
    return (Data(body.utf8), response)
  }
}

/// One person's sign-in. It stops working for good when they sign out.
final class FakeSignIn: AccessTokens {
  private let account: UUID
  private let ended = Mutex(false)

  init(_ user: User) { account = user.account }

  func end() { ended.withLock { $0 = true } }

  func current() async throws -> String {
    guard !ended.withLock({ $0 }) else { throw APIError.signInNeeded }
    return account.uuidString
  }

  func replacement(for rejected: String) async throws -> String { throw APIError.signInNeeded }
}
