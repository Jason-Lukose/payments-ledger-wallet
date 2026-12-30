import Foundation
import Synchronization
import WalletKit

/// Answers with what the test planned, in order, and remembers the requests.
final class FakeTransport: Transport {
  enum Answer {
    case json(Int, String, headers: [String: String] = [:])
    case failure(URLError.Code)
  }

  private struct State {
    var answers: [Answer]
    var requests: [URLRequest] = []
  }

  private let state: Mutex<State>

  init(_ answers: Answer...) {
    state = Mutex(State(answers: answers))
  }

  var requests: [URLRequest] { state.withLock { $0.requests } }

  func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
    let answer = state.withLock { state in
      state.requests.append(request)
      return state.answers.isEmpty ? nil : state.answers.removeFirst()
    }
    switch answer {
    case .json(let status, let body, let headers):
      guard let url = request.url,
        let response = HTTPURLResponse(
          url: url, statusCode: status, httpVersion: nil, headerFields: headers)
      else { throw URLError(.badURL) }
      return (Data(body.utf8), response)
    case .failure(let code):
      throw URLError(code)
    case nil:
      throw URLError(.resourceUnavailable)
    }
  }
}

/// Gives out "token-1", then "token-2" once that is refused, and so on.
final class FakeTokens: AccessTokens {
  private let number = Mutex(1)

  func current() async -> String {
    "token-\(number.withLock { $0 })"
  }

  func replacement(for rejected: String) async -> String {
    number.withLock {
      $0 += 1
      return "token-\($0)"
    }
  }
}
