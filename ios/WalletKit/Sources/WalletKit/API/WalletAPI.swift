import Foundation

/// The endpoints of the ledger that the app uses. It never repeats a request on its own, except
/// once with a new token after a 401. Repeating payments is a decision for the code that keeps
/// their keys.
public struct WalletAPI: Sendable {

  private let baseURL: URL
  private let transport: any Transport
  private let tokens: any AccessTokens

  public init(baseURL: URL, transport: any Transport, tokens: any AccessTokens) {
    self.baseURL = baseURL
    self.transport = transport
    self.tokens = tokens
  }

  /// Who is signed in. Creates their wallet the first time.
  public func me() async throws -> Profile {
    try await get("me")
  }

  public func balance(of account: UUID) async throws -> Balance {
    try await get("accounts", account.uuidString)
  }

  /// Newest first. No types means all of them.
  public func activity(
    of account: UUID, types: [ActivityType] = [], after cursor: String? = nil, limit: Int = 30
  ) async throws -> ActivityPage {
    var query = [URLQueryItem(name: "limit", value: String(limit))]
    query += types.map { URLQueryItem(name: "type", value: $0.rawValue) }
    if let cursor {
      query.append(URLQueryItem(name: "cursor", value: cursor))
    }
    return try await get("accounts", account.uuidString, "activity", query: query)
  }

  public func transfer(_ id: UUID) async throws -> TransferDetails {
    try await get("transfers", id.uuidString)
  }

  public func hold(_ id: UUID) async throws -> HoldDetails {
    try await get("holds", id.uuidString)
  }

  /// The person with exactly this username.
  public func recipient(_ username: String) async throws -> Person {
    try await get("recipients", username)
  }

  /// Sending the same key and values again returns the first result and moves nothing.
  public func send(
    _ amount: Money, to username: String, key: UUID
  ) async throws -> TransferReceipt {
    struct Body: Encodable {
      let amountMinor: Int64
      let currency: String
      let username: String
    }
    let body = Body(
      amountMinor: amount.minorUnits, currency: amount.currency, username: username)
    return try await post("transfers", body: body, key: key)
  }

  /// Adds test money. Repeating it is as safe as for `send`.
  public func deposit(_ amount: Money, key: UUID) async throws -> DepositReceipt {
    struct Body: Encodable {
      let amountMinor: Int64
      let currency: String
    }
    let body = Body(amountMinor: amount.minorUnits, currency: amount.currency)
    return try await post("deposits", body: body, key: key)
  }

  // MARK: - Requests

  private func get<Answer: Decodable>(
    _ path: String..., query: [URLQueryItem] = []
  ) async throws -> Answer {
    try await answer(to: URLRequest(url: url(path, query)))
  }

  private func post<Answer: Decodable>(
    _ path: String..., body: some Encodable, key: UUID
  ) async throws -> Answer {
    var request = URLRequest(url: url(path, []))
    request.httpMethod = "POST"
    request.httpBody = try JSONEncoder().encode(body)
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.setValue(key.uuidString, forHTTPHeaderField: "Idempotency-Key")
    return try await answer(to: request)
  }

  private func url(_ path: [String], _ query: [URLQueryItem]) -> URL {
    // Each part is escaped completely. A username typed as "../accounts" must stay a username.
    let escaped = path.map {
      $0.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(["-", "_"])) ?? ""
    }
    let url = baseURL.appending(path: "v1")
    let full = URL(string: url.absoluteString + "/" + escaped.joined(separator: "/")) ?? url
    return query.isEmpty ? full : full.appending(queryItems: query)
  }

  private func answer<Answer: Decodable>(to request: URLRequest) async throws -> Answer {
    let token = try await tokens.current()
    var (data, response) = try await send(request, token: token)
    if response.statusCode == 401 {
      let newToken = try await tokens.replacement(for: token)
      (data, response) = try await send(request, token: newToken)
    }
    if response.statusCode == 401 {
      throw APIError.signInNeeded
    }
    guard response.statusCode == 200 else {
      throw Self.error(data, response)
    }
    do {
      return try Self.decoder.decode(Answer.self, from: data)
    } catch {
      throw APIError.unreadable(status: 200)
    }
  }

  private func send(
    _ request: URLRequest, token: String
  ) async throws -> (Data, HTTPURLResponse) {
    var request = request
    request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    do {
      return try await transport.send(request)
    } catch let error as URLError where error.code != .cancelled {
      throw APIError.noAnswer
    } catch is URLError {
      throw CancellationError()
    }
  }

  private static func error(_ data: Data, _ response: HTTPURLResponse) -> APIError {
    struct Body: Decodable {
      let code: String
      let detail: String
      let errorId: UUID?
    }
    guard let body = try? decoder.decode(Body.self, from: data) else {
      return .unreadable(status: response.statusCode)
    }
    let seconds = response.value(forHTTPHeaderField: "Retry-After").flatMap(Int.init)
    return .problem(
      Problem(
        status: response.statusCode, code: ErrorCode(rawValue: body.code) ?? .unknown,
        detail: body.detail, errorID: body.errorId,
        retryAfter: seconds.map { .seconds(max(0, $0)) }))
  }

  static let decoder: JSONDecoder = {
    let decoder = JSONDecoder()
    // The server writes as many decimals of a second as it needs, and none for a whole second.
    decoder.dateDecodingStrategy = .custom { decoder in
      let text = try decoder.singleValueContainer().decode(String.self)
      let style = Date.ISO8601FormatStyle(includingFractionalSeconds: text.contains("."))
      return try style.parse(text)
    }
    return decoder
  }()
}
