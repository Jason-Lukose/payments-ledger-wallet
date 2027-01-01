import Foundation
import Testing

@testable import WalletKit

/// Compares the app's types with the document that the backend generates from its code, so that a
/// change on either side fails here and not on someone's phone.
struct ContractTests {
  private typealias JSON = [String: Any]

  private let document: [String: Any]

  init() throws {
    var folder = URL(filePath: #filePath)
    for _ in 0..<5 { folder.deleteLastPathComponent() }
    let file = try Data(contentsOf: folder.appending(path: "backend/openapi.json"))
    document = try #require(try JSONSerialization.jsonObject(with: file) as? [String: Any])
  }

  @Test func everyErrorCodeIsKnown() throws {
    let used = [
      ("/v1/me", "get"), ("/v1/accounts/{id}", "get"), ("/v1/accounts/{id}/activity", "get"),
      ("/v1/transfers/{id}", "get"), ("/v1/holds/{id}", "get"),
      ("/v1/recipients/{username}", "get"), ("/v1/transfers", "post"), ("/v1/deposits", "post"),
    ]
    var codes: Set<String> = []
    for (path, method) in used {
      let responses = try #require(value("paths", path, method, "responses") as? JSON)
      for (status, response) in responses where status != "200" {
        let text = try #require((response as? JSON)?["description"] as? String)
        codes.formUnion(text.components(separatedBy: ", "))
      }
    }
    #expect(codes.count > 15)
    #expect(codes.subtracting(ErrorCode.allCases.map(\.rawValue)) == [])
  }

  @Test func answersHaveEveryFieldTheAppReads() throws {
    try check(Profile.self, "Profile")
    try check(Person.self, "Recipient")
    try check(Balance.self, "AccountBalance")
    try check(ActivityPage.self, "Activity")
    try check(ActivityItem.self, "ActivityItem")
    try check(TransferDetails.self, "TransferDetails")
    try check(HoldDetails.self, "HoldWithHistory")
    try check(HistoryEvent.self, "TransferEvent")
    try check(HistoryEvent.self, "HoldEvent")
    try check(TransferReceipt.self, "TransferReceipt")
    try check(DepositReceipt.self, "DepositReceipt")
  }

  @Test func requestsSendExactlyWhatTheAPITakes() async throws {
    let transport = FakeTransport()
    let api = WalletAPI(
      baseURL: try #require(URL(string: "http://localhost:1")), transport: transport,
      tokens: FakeTokens())
    let money = Money(minorUnits: 1, currency: "USD")
    _ = try? await api.send(money, to: "bob", key: UUID())
    _ = try? await api.deposit(money, key: UUID())

    for (request, schema) in zip(transport.requests, ["PaymentRequest", "DepositRequest"]) {
      let body = try JSONSerialization.jsonObject(with: try #require(request.httpBody)) as? JSON
      let fields = try #require(value("components", "schemas", schema, "properties") as? JSON)
      #expect(body.map { Set($0.keys) } == Set(fields.keys))
    }
    #expect(transport.requests.count == 2)
  }

  /// Decodes the smallest answer that the document allows, and one for each value of each enum with
  /// every field present. In the full ones no optional may be nil: then the app has a wrong name.
  @MainActor @Test func theMostThatCanBeAddedIsWhatTheAPIAccepts() {
    let maximum = value(
      "components", "schemas", "DepositRequest", "properties", "amountMinor", "maximum")
    #expect(maximum as? Int64 == AddMoney.maximumMinorUnits)
  }

  private func check<Answer: Decodable>(_ type: Answer.Type, _ schema: String) throws {
    let decoder = WalletAPI.decoder
    let smallest = try example(schema, full: false, choice: 0)
    #expect(throws: Never.self, "\(schema) with only its required fields") {
      try decoder.decode(type, from: JSONSerialization.data(withJSONObject: smallest))
    }
    for choice in 0..<8 {
      let full = try example(schema, full: true, choice: choice)
      let answer = try decoder.decode(type, from: JSONSerialization.data(withJSONObject: full))
      for (name, value) in Mirror(reflecting: answer).children {
        #expect(!isNil(value), "\(schema).\(name ?? "?") is never filled")
        #expect((value as? ActivityType) != .other, "\(schema) has an unknown activity type")
        #expect((value as? HistoryEvent.Kind) != .other, "\(schema) has an unknown event")
      }
    }
  }

  private func isNil(_ value: Any) -> Bool {
    let mirror = Mirror(reflecting: value)
    return mirror.displayStyle == .optional && mirror.children.isEmpty
  }

  private func example(_ schema: String, full: Bool, choice: Int) throws -> JSON {
    let definition = try #require(value("components", "schemas", schema) as? JSON)
    let required = definition["required"] as? [String] ?? []
    let properties = try #require(definition["properties"] as? JSON)
    var result: JSON = [:]
    for (name, property) in properties where full || required.contains(name) {
      result[name] = try example(of: try #require(property as? JSON), full: full, choice: choice)
    }
    return result
  }

  private func example(of property: JSON, full: Bool, choice: Int) throws -> Any {
    if let reference = property["$ref"] as? String {
      let name = try #require(reference.components(separatedBy: "/").last)
      return try example(name, full: full, choice: choice)
    }
    if let values = property["enum"] as? [String] {
      return values[choice % values.count]
    }
    switch (property["type"] as? String, property["format"] as? String) {
    case ("array", _):
      let items = try #require(property["items"] as? JSON)
      return [try example(of: items, full: full, choice: choice)]
    case ("integer", _): return 7
    case ("boolean", _): return true
    case ("string", "uuid"): return UUID().uuidString
    case ("string", "date-time"): return "2026-12-30T18:00:00.123456Z"
    case ("string", _): return "text"
    default:
      Issue.record("no example for \(property)")
      return ""
    }
  }

  private func value(_ path: String...) -> Any? {
    path.reduce(document as Any?) { ($0 as? JSON)?[$1] }
  }
}
