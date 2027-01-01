import Foundation
import Observation

/// The steps of sending money: who, how much, review. What happens to the payment after that is the
/// work of `Payments`, so closing the screen and losing this object changes nothing.
@MainActor @Observable
public final class SendModel {

  public enum Recipient: Equatable, Sendable {
    /// What is typed now hasn't been looked up.
    case notChosen
    case searching
    case found(Person)
    case problem(RecipientProblem)
  }

  public enum RecipientProblem: Equatable, Sendable {
    case missing
    case nobody
    case yourself
    case noResult(APIError)
  }

  // MARK: - State

  public var username = "" {
    didSet {
      guard username != oldValue else { return }
      // Whoever was found belongs to the old entry. So does an answer that is still on its way.
      entry += 1
      recipient = .notChosen
    }
  }
  public private(set) var recipient = Recipient.notChosen

  public var amountText = "" {
    didSet {
      if amountText != oldValue { showsAmountProblem = false }
    }
  }

  /// What is on the review step. Nil before it.
  public private(set) var draft: PaymentDraft?
  public private(set) var isConfirming = false
  /// Why the last tap on the review step didn't start a payment.
  public private(set) var notStarted: PaymentNotStarted?

  private let payments: Payments
  private let profile: Profile
  private let locale: Locale
  private let lookUp: @Sendable (String) async throws -> Person
  private let oldResult: Payment.ID?
  private var entry = 0
  private var showsAmountProblem = false
  private var hadPayment: Bool

  public convenience init(payments: Payments, profile: Profile) {
    let api = payments.api
    self.init(payments: payments, profile: profile) { try await api.recipient($0) }
  }

  init(
    payments: Payments, profile: Profile, locale: Locale = .current,
    lookUp: @escaping @Sendable (String) async throws -> Person
  ) {
    self.payments = payments
    self.profile = profile
    self.locale = locale
    self.lookUp = lookUp
    let current = payments.current
    let isUnfinished = current.map { !$0.isFinished } ?? false
    oldResult = isUnfinished ? nil : current?.id
    hadPayment = isUnfinished
  }

  /// Whether to show the payment instead of the form: the one just confirmed, or one that was still
  /// unfinished. A result from before this screen was opened doesn't stand in the way of a new one.
  public var showsPayment: Bool {
    payments.current.map { $0.id != oldResult } ?? hadPayment
  }

  /// The person has seen the result, so there is nothing left to do here.
  public var isOver: Bool { hadPayment && payments.current == nil }

  // MARK: - Recipient

  /// Looks up what is typed, unless that is already done or on its way.
  public func findRecipient() async {
    switch recipient {
    case .searching, .found: return
    case .notChosen, .problem: break
    }
    var name = username.trimmingCharacters(in: .whitespaces)
    if name.hasPrefix("@") { name.removeFirst() }
    guard !name.isEmpty else {
      recipient = .problem(.missing)
      return
    }
    let asked = entry
    recipient = .searching
    let answer = await search(name)
    guard asked == entry else { return }
    recipient = answer
  }

  private func search(_ name: String) async -> Recipient {
    do {
      let person = try await lookUp(name)
      return person.username == profile.username ? .problem(.yourself) : .found(person)
    } catch APIError.problem(let problem) where problem.code == .recipientNotFound {
      return .problem(.nobody)
    } catch APIError.unreadable(status: 400) {
      // The web server itself refuses a few characters, such as "/". No username has them.
      return .problem(.nobody)
    } catch {
      return .problem(.noResult(error as? APIError ?? .noAnswer))
    }
  }

  // MARK: - Amount

  /// Nil until the typed amount is complete and clear.
  public var amount: Money? { try? typedAmount() }

  /// Nil while the person is still typing: "0" may become "0.50".
  public var amountProblem: AmountInput.Problem? {
    guard showsAmountProblem else { return nil }
    do throws(AmountInput.Problem) {
      _ = try typedAmount()
      return nil
    } catch {
      return error
    }
  }

  /// Call this when the person leaves the field. An empty one is no mistake yet.
  public func amountEntered() {
    if !amountText.isEmpty { showsAmountProblem = true }
  }

  /// Only for a hint. The balance on the phone may be old, so it is the server that decides.
  public func isMore(than available: Money) -> Bool {
    guard let amount, amount.currency == available.currency else { return false }
    return amount.minorUnits > available.minorUnits
  }

  private func typedAmount() throws(AmountInput.Problem) -> Money {
    try AmountInput.parse(amountText, currency: profile.currency, locale: locale)
  }

  // MARK: - Review

  /// Makes the draft, once. Its id becomes the idempotency key, so every tap on this review is the
  /// same payment. If something is missing, it says so instead.
  public func startReview() {
    showsAmountProblem = true
    if recipient == .notChosen {
      recipient = .problem(.missing)
    }
    guard draft == nil, case .found(let person) = recipient, let amount else { return }
    notStarted = nil
    draft = PaymentDraft(.transfer(to: person), amount: amount)
  }

  /// Back to the form, to change something. The next review is a new draft.
  public func leaveReview() {
    guard !isConfirming else { return }
    draft = nil
    notStarted = nil
  }

  /// The limit, if this payment is above it and Face ID or the passcode will be asked for.
  public func approvalLimit(for draft: PaymentDraft) -> Money? {
    payments.limit.needsApproval(draft.amount) ? payments.limit.amount : nil
  }

  /// `shown` is the draft that the person sees, so nothing else can be sent.
  public func confirm(_ shown: PaymentDraft) async {
    guard !isConfirming else { return }
    isConfirming = true
    defer { isConfirming = false }
    notStarted = nil
    do throws(PaymentNotStarted) {
      try await payments.confirm(shown)
      hadPayment = true
    } catch .alreadyConfirmed {
      // A second tap. The payment is on its way, and is shown.
      hadPayment = true
    } catch {
      notStarted = error
      if error == .unfinishedPayment {
        // Usually it is shown already. If it couldn't be read from the disk before, try that again.
        try? await payments.start()
        hadPayment = payments.current != nil
      }
    }
  }
}
