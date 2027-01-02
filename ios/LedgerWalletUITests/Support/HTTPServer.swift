import Foundation
import Network

struct HTTPRequest {
  let method: String
  let path: String
  let query: [URLQueryItem]
  /// Names in lower case.
  let headers: [String: String]
  let body: Data
}

struct HTTPAnswer {
  let status: Int
  let body: String

  static func ok(_ body: String) -> HTTPAnswer { HTTPAnswer(status: 200, body: body) }
  static func problem(_ status: Int, _ code: String) -> HTTPAnswer {
    HTTPAnswer(status: status, body: #"{"code": "\#(code)", "detail": "From the fake server"}"#)
  }
}

/// Just enough HTTP for the screen tests: one request per connection, from this Mac only.
final class HTTPServer: Sendable {
  typealias Handler = @Sendable (HTTPRequest) -> HTTPAnswer?

  private let queue = DispatchQueue(label: "fake server")
  private let listener: NWListener?

  init() {
    let settings = NWParameters.tcp
    settings.requiredInterfaceType = .loopback
    listener = try? NWListener(using: settings)
  }

  deinit { listener?.cancel() }

  /// Returns its address. The system chooses a free port.
  func start(_ handler: @escaping Handler) async throws -> String {
    guard let listener else { throw URLError(.cannotConnectToHost) }
    listener.newConnectionHandler = { [queue] connection in
      connection.start(queue: queue)
      Self.receive(connection, Data(), handler)
    }
    let states = AsyncStream<NWListener.State> { continuation in
      listener.stateUpdateHandler = { continuation.yield($0) }
      listener.start(queue: queue)
    }
    for await state in states {
      switch state {
      case .ready:
        guard let port = listener.port else { throw URLError(.cannotConnectToHost) }
        return "http://localhost:\(port.rawValue)"
      case .failed, .cancelled: throw URLError(.cannotConnectToHost)
      default: continue
      }
    }
    throw URLError(.cannotConnectToHost)
  }

  private static func receive(
    _ connection: NWConnection, _ received: Data, _ handler: @escaping Handler
  ) {
    connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { data, _, isDone, _ in
      let received = received + (data ?? Data())
      if let request = parse(received) {
        guard let answer = handler(request) else {
          connection.cancel()
          return
        }
        connection.send(
          content: bytes(answer), completion: .contentProcessed { _ in connection.cancel() })
      } else if isDone || data == nil {
        connection.cancel()
      } else {
        receive(connection, received, handler)
      }
    }
  }

  /// Nil until the whole request is there.
  private static func parse(_ data: Data) -> HTTPRequest? {
    guard let end = data.firstRange(of: Data("\r\n\r\n".utf8)) else { return nil }
    let lines = String(decoding: data[..<end.lowerBound], as: UTF8.self)
      .components(separatedBy: "\r\n")
    let start = lines[0].split(separator: " ").map(String.init)
    guard start.count == 3, let url = URLComponents(string: start[1]) else { return nil }
    var headers: [String: String] = [:]
    for line in lines.dropFirst() {
      let parts = line.split(separator: ":", maxSplits: 1)
      guard parts.count == 2 else { continue }
      headers[parts[0].lowercased()] = parts[1].trimmingCharacters(in: .whitespaces)
    }
    let body = data[end.upperBound...]
    guard body.count >= headers["content-length"].flatMap(Int.init) ?? 0 else { return nil }
    return HTTPRequest(
      method: start[0], path: url.path, query: url.queryItems ?? [], headers: headers,
      body: Data(body))
  }

  private static func bytes(_ answer: HTTPAnswer) -> Data {
    let type = answer.status == 200 ? "application/json" : "application/problem+json"
    return Data(
      """
      HTTP/1.1 \(answer.status) Fake\r
      Content-Type: \(type)\r
      Content-Length: \(answer.body.utf8.count)\r
      Connection: close\r
      \r
      \(answer.body)
      """.utf8)
  }
}
