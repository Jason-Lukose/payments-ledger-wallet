/// The stable codes of the API's errors, for the endpoints this app uses. `ContractTests` compares
/// them with `backend/openapi.json`.
public enum ErrorCode: String, CaseIterable, Sendable {
  case malformedRequest = "MALFORMED_REQUEST"
  case validationFailed = "VALIDATION_FAILED"
  case missingHeader = "MISSING_HEADER"
  case unauthenticated = "UNAUTHENTICATED"
  case notFound = "NOT_FOUND"
  case accountNotFound = "ACCOUNT_NOT_FOUND"
  case recipientNotFound = "RECIPIENT_NOT_FOUND"
  case usernameTaken = "USERNAME_TAKEN"
  case requestInProgress = "REQUEST_IN_PROGRESS"
  case payloadTooLarge = "PAYLOAD_TOO_LARGE"
  case unsupportedMediaType = "UNSUPPORTED_MEDIA_TYPE"
  case profileNotAllowed = "PROFILE_NOT_ALLOWED"
  case profileRequired = "PROFILE_REQUIRED"
  case insufficientFunds = "INSUFFICIENT_FUNDS"
  case currencyMismatch = "CURRENCY_MISMATCH"
  case sameAccount = "SAME_ACCOUNT"
  case idempotencyKeyReused = "IDEMPOTENCY_KEY_REUSED"
  case tooManyRequests = "TOO_MANY_REQUESTS"
  case internalError = "INTERNAL_ERROR"
  case serviceUnavailable = "SERVICE_UNAVAILABLE"
  case signInUnavailable = "SIGN_IN_UNAVAILABLE"
  /// A code that this version of the app doesn't know. It says nothing about the request.
  case unknown = ""
}
