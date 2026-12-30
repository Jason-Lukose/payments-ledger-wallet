import Foundation

/// Why there is no result. For a payment, only some of these mean that it didn't happen.
public enum APIError: Error, Equatable, Sendable {
  /// The connection failed or took too long. The server may have carried out the request.
  case noAnswer
  /// The server refuses the token, even a new one.
  case signInNeeded
  /// The server answered with an error.
  case problem(Problem)
  /// Something answered, but not in a way this app understands.
  case unreadable(status: Int)
}

public struct Problem: Equatable, Sendable {
  public let status: Int
  public let code: ErrorCode
  /// Written for people, but in English only. Prefer a text chosen by `code`.
  public let detail: String
  /// Finds this error in the server's log.
  public let errorID: UUID?
  public let retryAfter: Duration?

  public init(
    status: Int, code: ErrorCode, detail: String = "", errorID: UUID? = nil,
    retryAfter: Duration? = nil
  ) {
    self.status = status
    self.code = code
    self.detail = detail
    self.errorID = errorID
    self.retryAfter = retryAfter
  }
}
