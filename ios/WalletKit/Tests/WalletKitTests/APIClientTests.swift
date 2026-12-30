import Foundation
import Testing

@testable import WalletKit

private let account = UUID()
private let receipt = """
  {"transferId": "\(UUID())", "amountMinor": 250, "currency": "USD", "feeMinor": 0,
   "counterparty": {"username": "bob", "displayName": "Bob"}}
  """

private func api(_ transport: FakeTransport) throws -> WalletAPI {
  WalletAPI(
    baseURL: try #require(URL(string: "http://localhost:1")), transport: transport,
    tokens: FakeTokens())
}

private func problem(_ code: String) -> String {
  #"{"title": "t", "status": 0, "code": "\#(code)", "detail": "d"}"#
}

struct APIClientTests {
  @Test func aPaymentCarriesItsKeyAndExactAmount() async throws {
    let transport = FakeTransport(.json(200, receipt))
    let key = UUID()

    let answer = try await api(transport).send(
      Money(minorUnits: 9_007_199_254_740_993, currency: "USD"), to: "bob", key: key)

    #expect(answer.amount == Money(minorUnits: 250, currency: "USD"))
    let request = try #require(transport.requests.first)
    #expect(request.httpMethod == "POST")
    #expect(request.url?.absoluteString == "http://localhost:1/v1/transfers")
    #expect(request.value(forHTTPHeaderField: "Idempotency-Key") == key.uuidString)
    #expect(request.value(forHTTPHeaderField: "Authorization") == "Bearer token-1")
    let body = String(decoding: try #require(request.httpBody), as: UTF8.self)
    #expect(body.contains(#""amountMinor":9007199254740993"#))
  }

  @Test func aRefusedTokenIsReplacedAndTheSameRequestSentAgain() async throws {
    let transport = FakeTransport(.json(401, problem("UNAUTHENTICATED")), .json(200, receipt))

    _ = try await api(transport).send(
      Money(minorUnits: 250, currency: "USD"), to: "bob", key: UUID())

    let requests = transport.requests
    #expect(requests.count == 2)
    #expect(
      requests.map { $0.value(forHTTPHeaderField: "Authorization") } == [
        "Bearer token-1", "Bearer token-2",
      ])
    #expect(
      Set(requests.map { $0.value(forHTTPHeaderField: "Idempotency-Key") }).count == 1)
    #expect(requests[0].httpBody == requests[1].httpBody)
  }

  @Test func aSecondRefusalAsksForSignIn() async throws {
    let refused = FakeTransport.Answer.json(401, problem("UNAUTHENTICATED"))
    let transport = FakeTransport(refused, refused, refused)

    await #expect(throws: APIError.signInNeeded) { try await api(transport).me() }
    #expect(transport.requests.count == 2)
  }

  @Test(arguments: [URLError.Code.timedOut, .networkConnectionLost, .notConnectedToInternet])
  func aLostConnectionIsNoAnswerAndIsNotRepeated(code: URLError.Code) async throws {
    let transport = FakeTransport(.failure(code))

    await #expect(throws: APIError.noAnswer) { try await api(transport).me() }
    #expect(transport.requests.count == 1)
  }

  @Test func cancellingIsNotALostConnection() async throws {
    let transport = FakeTransport(.failure(.cancelled))
    await #expect(throws: CancellationError.self) { try await api(transport).me() }
  }

  @Test func errorsKeepTheirCodeAndWaitingTime() async throws {
    let id = UUID()
    let transport = FakeTransport(
      .json(429, problem("TOO_MANY_REQUESTS"), headers: ["Retry-After": "3"]),
      .json(500, #"{"code": "INTERNAL_ERROR", "detail": "d", "errorId": "\#(id)"}"#),
      .json(422, problem("ADDED_NEXT_YEAR")))
    let api = try api(transport)

    await #expect(
      throws: APIError.problem(
        Problem(status: 429, code: .tooManyRequests, detail: "d", retryAfter: .seconds(3)))
    ) { try await api.me() }
    await #expect(
      throws: APIError.problem(
        Problem(status: 500, code: .internalError, detail: "d", errorID: id))
    ) { try await api.me() }
    await #expect(
      throws: APIError.problem(Problem(status: 422, code: .unknown, detail: "d"))
    ) { try await api.me() }
  }

  @Test func answersThatAreNotFromTheAPI() async throws {
    // For example a hotel's Wi-Fi sign-in page.
    let page = "<html>Welcome</html>"
    let transport = FakeTransport(.json(200, page), .json(503, page), .json(302, ""))
    let api = try api(transport)

    for status in [200, 503, 302] {
      await #expect(throws: APIError.unreadable(status: status)) { try await api.me() }
    }
  }

  @Test func aUsernameCannotChangeTheAddress() async throws {
    let transport = FakeTransport(.json(404, problem("RECIPIENT_NOT_FOUND")))
    _ = try? await api(transport).recipient("../me?x=1#é")

    #expect(
      transport.requests.first?.url?.absoluteString
        == "http://localhost:1/v1/recipients/%2E%2E%2Fme%3Fx%3D1%23%C3%A9")
  }

  @Test func activityFiltersAndPages() async throws {
    let transport = FakeTransport(.json(200, #"{"items": []}"#))
    let page = try await api(transport).activity(
      of: account, types: [.transfer, .refund], after: "abc", limit: 5)

    #expect(page.nextCursor == nil)
    #expect(
      transport.requests.first?.url?.query() == "limit=5&type=TRANSFER&type=REFUND&cursor=abc")
  }

  @Test(arguments: [
    ("2026-12-30T18:00:00Z", 0), ("2026-12-30T18:00:00.5Z", 500),
    ("2026-12-30T18:00:00.123456Z", 123),
  ])
  func timesWithAnyNumberOfDecimals(text: String, milliseconds: Int) throws {
    let date = try WalletAPI.decoder.decode([Date].self, from: Data(#"["\#(text)"]"#.utf8))[0]
    let whole = try Date.ISO8601FormatStyle().parse("2026-12-30T18:00:00Z")
    #expect(Int((date.timeIntervalSince(whole) * 1000).rounded(.down)) == milliseconds)
  }

  @Test func typesFromTheFuture() throws {
    let types = try WalletAPI.decoder.decode(
      [ActivityType].self, from: Data(#"["DEPOSIT", "CASHBACK"]"#.utf8))
    #expect(types == [.deposit, .other])
    let events = try WalletAPI.decoder.decode(
      [HistoryEvent.Kind].self, from: Data(#"["SENT", "DISPUTED"]"#.utf8))
    #expect(events == [.sent, .other])
  }
}
