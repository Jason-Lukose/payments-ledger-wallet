import Foundation
import WalletKit

// What went wrong, in words for the person using the app. They say what to do next, and never claim
// more about a payment than the app knows.

extension APIError {
  /// For reading, not for payments: the result of a payment is a `PaymentOutcome`.
  var explanation: LocalizedStringResource {
    switch self {
    case .noAnswer: "Can't connect. Check your internet connection."
    case .signInNeeded: "Your sign-in has expired. Please sign in again."
    case .problem(let problem) where problem.code == .tooManyRequests:
      "Too many requests. Wait a moment, then try again."
    case .problem, .unreadable: "The wallet service has a problem. Please try again later."
    }
  }
}

extension PaymentNotStarted {
  /// Nil if there is nothing to tell.
  var explanation: LocalizedStringResource? {
    switch self {
    case .alreadyConfirmed: nil
    case .unfinishedPayment:
      "Your last payment isn't finished yet. You can make a new one when its result is known."
    case .offline: "You're offline. Nothing was sent."
    case .notApproved: "Not confirmed. Nothing was sent."
    case .noPasscode:
      "This amount needs Face ID or a passcode, and this phone has none. Nothing was sent."
    case .notSaved: "The payment couldn't be saved on this phone. Nothing was sent."
    case .signedOut: "You're signed out. Nothing was sent."
    }
  }
}

extension ErrorCode {
  /// Why a payment was refused. Only for `PaymentOutcome.refused`, where that is certain.
  var refusal: LocalizedStringResource {
    switch self {
    case .insufficientFunds: "You don't have enough money for this payment."
    case .sameAccount: "You can't send money to yourself."
    case .recipientNotFound: "There is nobody with this username."
    case .currencyMismatch: "The recipient's wallet uses another currency."
    default: "The payment was refused."
    }
  }
}

extension AmountInput.Problem {
  /// Nil while nothing has been typed.
  var explanation: LocalizedStringResource? {
    switch self {
    case .empty: nil
    case .notAnAmount: "Enter an amount, such as 12.50."
    case .tooManyDecimals: "Too many digits after the decimal separator."
    case .tooLarge: "This amount is too large."
    case .zero: "Enter an amount above zero."
    }
  }
}
