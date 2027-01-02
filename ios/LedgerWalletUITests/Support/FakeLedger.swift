import Foundation
import Synchronization

/// A small ledger for screen tests. It answers like the real API as far as the screens need, and can
/// lose answers on purpose. What the real API does is tested elsewhere: in the backend, by
/// `ContractTests` and by `make ios-e2e`.
final class FakeLedger: Sendable {

  enum Fault {
    /// The payment is carried out, but its answer never arrives.
    case loseAnswer
    case loseRequest
    /// Refused before the payment is looked at, as for a rate limit.
    case refuse(Int, String)
  }

  struct Entry {
    var id = UUID()
    var type: String
    var amountMinor: Int
    /// A username.
    var counterparty: String?
    var transferID: UUID?
    var holdID: UUID?
    /// Before now.
    var minutesAgo = 0
  }

  struct Payment: Hashable {
    let key: String
    let username: String?
    let amountMinor: Int
  }

  struct State {
    var isDown = false
    /// Only the balance can't be read. The app still learns who signed in.
    var balanceFails = false
    var availableMinor = 250_00
    var heldMinor = 0
    /// Newest first.
    var entries: [Entry] = []
    var people = ["alice": "Alice Example", "bob": "Bob Example"]
    /// What `GET /v1/transfers/{id}` and `/v1/holds/{id}` return, as JSON.
    var details: [UUID: String] = [:]
    /// For the next requests to pay, in order.
    var faults: [Fault] = []
    /// Every payment that moved money.
    var payments: [Payment] = []
    /// Every request, such as "GET /v1/me".
    var requests: [String] = []
    fileprivate var results: [String: HTTPAnswer] = [:]
  }

  let account = UUID()
  private let state: Mutex<State>
  private let http = HTTPServer()

  init(_ change: (inout State) -> Void = { _ in }) {
    var state = State()
    change(&state)
    self.state = Mutex(state)
  }

  /// Returns its address.
  func start() async throws -> String {
    try await http.start { [weak self] in self?.answer(to: $0) }
  }

  /// Reads or changes what the ledger has, also while the app runs.
  @discardableResult
  func with<Result: Sendable>(_ work: (inout State) -> Result) -> Result {
    state.withLock { work(&$0) }
  }

  /// Nil closes the connection without an answer.
  private func answer(to request: HTTPRequest) -> HTTPAnswer? {
    state.withLock { state in
      state.requests.append("\(request.method) \(request.path)")
      if state.isDown { return nil }
      let path = request.path.split(separator: "/").map(String.init)
      switch (request.method, path.first, path.dropFirst().first) {
      case ("GET", "v1", "me"):
        return .ok(
          """
          {"accountId": "\(account)", "currency": "USD", "username": "alice",
           "displayName": "\(state.people["alice"] ?? "")"}
          """)
      case ("GET", "v1", "accounts") where path.last == "activity":
        return activity(request, state)
      case ("GET", "v1", "accounts") where state.balanceFails:
        return .problem(503, "SERVICE_UNAVAILABLE")
      case ("GET", "v1", "accounts"):
        return .ok(
          """
          {"accountId": "\(account)", "currency": "USD",
           "availableMinor": \(state.availableMinor), "pendingMinor": \(state.heldMinor)}
          """)
      case ("GET", "v1", "recipients"):
        let username = path.last ?? ""
        guard state.people[username] != nil else { return .problem(404, "RECIPIENT_NOT_FOUND") }
        return .ok(Self.person(username, state))
      case ("GET", "v1", "transfers"), ("GET", "v1", "holds"):
        guard let id = UUID(uuidString: path.last ?? ""), let details = state.details[id] else {
          return .problem(404, "NOT_FOUND")
        }
        return .ok(details)
      case ("POST", "v1", "transfers"), ("POST", "v1", "deposits"):
        return pay(request, &state)
      default:
        return .problem(404, "NOT_FOUND")
      }
    }
  }

  private func activity(_ request: HTTPRequest, _ state: State) -> HTTPAnswer {
    let types = request.query.filter { $0.name == "type" }.compactMap(\.value)
    func value(_ name: String) -> String? { request.query.first { $0.name == name }?.value }
    // Like the real one, the cursor is the last entry that was read. So it stays right when new
    // entries arrive, and with any filter.
    var older = state.entries[...]
    if let cursor = value("cursor") {
      guard let last = older.firstIndex(where: { $0.id.uuidString == cursor }) else {
        return .problem(400, "VALIDATION_FAILED")
      }
      older = older[(last + 1)...]
    }
    let matching = older.filter { types.isEmpty || types.contains($0.type) }
    let page = matching.prefix(value("limit").flatMap(Int.init) ?? 30)
    let next =
      page.count < matching.count ? #", "nextCursor": "\#(page.last?.id.uuidString ?? "")""# : ""
    let items = page.map { entry in
      var fields = [
        #""entryId": "\#(entry.id)""#, #""type": "\#(entry.type)""#,
        #""amountMinor": \#(entry.amountMinor)"#, #""currency": "USD""#,
        #""createdAt": "\#(Self.time(minutesAgo: entry.minutesAgo))""#,
      ]
      if let username = entry.counterparty {
        fields.append(#""counterparty": \#(Self.person(username, state))"#)
      }
      if let id = entry.transferID { fields.append(#""transferId": "\#(id)""#) }
      if let id = entry.holdID { fields.append(#""holdId": "\#(id)""#) }
      return "{" + fields.joined(separator: ", ") + "}"
    }
    return .ok(#"{"items": [\#(items.joined(separator: ", "))]\#(next)}"#)
  }

  private func pay(_ request: HTTPRequest, _ state: inout State) -> HTTPAnswer? {
    struct Body: Decodable {
      let username: String?
      let amountMinor: Int
    }
    guard let key = request.headers["idempotency-key"],
      let body = try? JSONDecoder().decode(Body.self, from: request.body)
    else { return .problem(400, "VALIDATION_FAILED") }

    let fault = state.faults.isEmpty ? nil : state.faults.removeFirst()
    switch fault {
    case .loseRequest: return nil
    case .refuse(let status, let code): return .problem(status, code)
    case .loseAnswer, nil: break
    }
    let answer = state.results[key] ?? carryOut(key, body.username, body.amountMinor, &state)
    if case .loseAnswer = fault { return nil }
    return answer
  }

  private func carryOut(
    _ key: String, _ username: String?, _ amount: Int, _ state: inout State
  ) -> HTTPAnswer {
    if let username, state.people[username] == nil { return .problem(404, "RECIPIENT_NOT_FOUND") }
    let answer: HTTPAnswer
    if username == "alice" {
      answer = .problem(422, "SAME_ACCOUNT")
    } else if username != nil, state.availableMinor < amount {
      answer = .problem(422, "INSUFFICIENT_FUNDS")
    } else {
      let change = username == nil ? amount : -amount
      let transfer = username.map { _ in UUID() }
      state.availableMinor += change
      state.payments.append(Payment(key: key, username: username, amountMinor: amount))
      state.entries.insert(
        Entry(
          type: username == nil ? "DEPOSIT" : "TRANSFER", amountMinor: change,
          counterparty: username, transferID: transfer), at: 0)
      var fields = #""amountMinor": \#(amount), "currency": "USD""#
      if let username, let transfer {
        fields += #", "transferId": "\#(transfer)", "feeMinor": 0, "#
        fields += #""counterparty": \#(Self.person(username, state))"#
      }
      answer = .ok("{\(fields)}")
    }
    state.results[key] = answer
    return answer
  }

  private static func person(_ username: String, _ state: State) -> String {
    #"{"username": "\#(username)", "displayName": "\#(state.people[username] ?? username)"}"#
  }

  /// As the API writes times.
  static func time(minutesAgo: Int) -> String {
    Date.now.addingTimeInterval(TimeInterval(-60 * minutesAgo)).ISO8601Format()
  }
}
