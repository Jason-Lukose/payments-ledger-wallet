import Foundation
import Synchronization

@testable import WalletKit

/// Answers questions about one account's activity. Like the real API, its cursor marks a position
/// that stays the same when new entries arrive.
final class ActivityServer: Transport {

  struct Entry: Hashable, Sendable {
    let id = UUID()
    var type = ActivityType.transfer
  }

  struct Request: Hashable, Sendable {
    let types: [String]
    let cursor: String?
    let limit: Int
  }

  private struct State {
    /// Newest first.
    var entries: [Entry]
    var requests: [Request] = []
    var isDown = false
    var failAfter: Int?
    var repeatsLast = false
    var isHolding = false
    var held: [CheckedContinuation<Void, Never>] = []
    var open = 0
    var mostOpen = 0
    var details: [String: (status: Int, body: String)] = [:]
  }

  private let state: Mutex<State>
  /// How many entries one page looks at. Only those that match are in the page, so a filtered page
  /// can be short or empty and still have a next one.
  private let entriesPerPage: @Sendable () -> Int

  init(_ entries: [Entry], entriesPerPage: @escaping @Sendable () -> Int = { 30 }) {
    state = Mutex(State(entries: entries))
    self.entriesPerPage = entriesPerPage
  }

  var entries: [Entry] { state.withLock { $0.entries } }
  var requests: [Request] { state.withLock { $0.requests } }
  var mostOpen: Int { state.withLock { $0.mostOpen } }
  var heldCount: Int { state.withLock { $0.held.count } }

  func arrive(_ entry: Entry) { state.withLock { $0.entries.insert(entry, at: 0) } }
  func setDown(_ isDown: Bool) { state.withLock { $0.isDown = isDown } }
  /// The next pages are answered, then the connection fails.
  func fail(afterPages count: Int) { state.withLock { $0.failAfter = count } }
  /// Each page begins with the last entry of the page before, which the real API never does.
  func repeatLastEntries() { state.withLock { $0.repeatsLast = true } }
  func setDetail(_ path: String, _ status: Int, _ body: String) {
    state.withLock { $0.details[path] = (status, body) }
  }

  /// Requests wait for `release()`, also if the app has cancelled them: their answers are late.
  func hold() { state.withLock { $0.isHolding = true } }
  func release() {
    state.withLock { state in
      state.isHolding = false
      state.held.forEach { $0.resume() }
      state.held = []
    }
  }
  /// Answers only the request that came first. The others keep waiting.
  func releaseFirst() { state.withLock { $0.held.removeFirst().resume() } }

  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    guard let url = request.url else { throw URLError(.badURL) }
    let query =
      URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []

    let isDown = state.withLock { state in
      state.open += 1
      state.mostOpen = max(state.mostOpen, state.open)
      if let left = state.failAfter {
        state.failAfter = left == 0 ? nil : left - 1
        if left == 0 { return true }
      }
      return state.isDown
    }
    defer { state.withLock { $0.open -= 1 } }
    let (status, body) = state.withLock { answer(url, query, &$0) }
    await withCheckedContinuation { continuation in
      state.withLock { state in
        if state.isHolding {
          state.held.append(continuation)
        } else {
          continuation.resume()
        }
      }
    }
    if isDown { throw URLError(.notConnectedToInternet) }
    guard
      let response = HTTPURLResponse(
        url: url, statusCode: status, httpVersion: nil, headerFields: nil)
    else { throw URLError(.badURL) }
    return (Data(body.utf8), response)
  }

  private func answer(
    _ url: URL, _ query: [URLQueryItem], _ state: inout State
  ) -> (Int, String) {
    guard url.path().hasSuffix("/activity") else {
      if url.path().contains("/accounts/") {
        return (
          200,
          """
          {"accountId": "\(UUID())", "currency": "USD", "availableMinor": 1, "pendingMinor": 0}
          """
        )
      }
      return state.details[url.lastPathComponent] ?? (404, FakeServer.problem("NOT_FOUND"))
    }
    let types = query.filter { $0.name == "type" }.compactMap(\.value)
    let cursor = query.first { $0.name == "cursor" }?.value
    let limit = query.first { $0.name == "limit" }?.value.flatMap(Int.init) ?? 20
    state.requests.append(Request(types: types, cursor: cursor, limit: limit))

    var start = 0
    if let cursor {
      guard let index = state.entries.firstIndex(where: { $0.id.uuidString == cursor }) else {
        return (400, FakeServer.problem("VALIDATION_FAILED"))
      }
      start = state.repeatsLast ? index : index + 1
    }
    let page = state.entries.dropFirst(start).prefix(min(limit, entriesPerPage()))
    let items = page.filter { types.isEmpty || types.contains($0.type.rawValue) }.map {
      """
      {"entryId": "\($0.id)", "type": "\($0.type.rawValue)", "amountMinor": -5, "currency": "USD",
       "createdAt": "2026-12-30T18:00:00Z"}
      """
    }
    let isLast = start + page.count >= state.entries.count
    let next = isLast ? "" : #", "nextCursor": "\#(page.last?.id.uuidString ?? "")""#
    return (200, #"{"items": [\#(items.joined(separator: ","))]\#(next)}"#)
  }
}
