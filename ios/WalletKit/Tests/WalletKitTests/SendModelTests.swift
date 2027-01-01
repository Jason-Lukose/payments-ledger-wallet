import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")
private let carol = User(username: "carol")

/// Looks people up like the API. A test can make it wait, to decide which answer comes first.
@MainActor
private final class Directory {
  var people = [alice, bob, carol].map(\.person)
  var error: APIError?
  var isSlow = false
  private(set) var asked: [String] = []
  private var waiting: [String: CheckedContinuation<Void, Never>] = [:]

  func find(_ username: String) async throws -> Person {
    asked.append(username)
    if isSlow {
      await withCheckedContinuation { waiting[username] = $0 }
    }
    if let error { throw error }
    // The real API ignores upper and lower case here, and answers with the stored name.
    guard let person = people.first(where: { $0.username == username.lowercased() }) else {
      throw APIError.problem(Problem(status: 404, code: .recipientNotFound))
    }
    return person
  }

  func isWaiting(for username: String) -> Bool { waiting[username] != nil }
  func answer(_ username: String) { waiting.removeValue(forKey: username)?.resume() }
}

@MainActor
@Suite(.timeLimit(.minutes(1)))
struct SendModelTests {
  let phone: Phone
  private let directory = Directory()

  init() throws { phone = try Phone(alice, others: [bob, carol]) }

  private func open() -> SendModel {
    let profile = Profile(
      accountId: alice.account, currency: "USD", username: "alice", displayName: "Alice")
    return SendModel(
      payments: phone.payments, profile: profile, locale: Locale(identifier: "en_US")
    ) { [directory] in try await directory.find($0) }
  }

  /// A review of a payment to Bob.
  private func review(_ amount: String = "5") async throws -> (SendModel, PaymentDraft) {
    let model = open()
    model.username = "bob"
    await model.findRecipient()
    model.amountText = amount
    model.startReview()
    return (model, try #require(model.draft))
  }

  // MARK: - Recipient

  @Test(arguments: ["bob", "@bob", " bob ", "Bob"])
  func aUsernameIsFound(typed: String) async {
    let model = open()
    model.username = typed
    await model.findRecipient()
    #expect(model.recipient == .found(bob.person))
  }

  @Test(arguments: ["", " ", "@"])
  func nothingTypedIsNotLookedUp(typed: String) async {
    let model = open()
    model.username = typed
    await model.findRecipient()
    #expect(model.recipient == .problem(.missing))
    #expect(directory.asked.isEmpty)
  }

  @Test func someoneUnknownAndYourselfAreProblems() async {
    let model = open()
    model.username = "nobody"
    await model.findRecipient()
    #expect(model.recipient == .problem(.nobody))
    model.username = "Alice"
    await model.findRecipient()
    #expect(model.recipient == .problem(.yourself))
  }

  @Test func aFailedLookupCanBeTriedAgain() async {
    let limited = APIError.problem(Problem(status: 429, code: .tooManyRequests))
    let model = open()
    model.username = "bob"
    for error in [APIError.noAnswer, limited] {
      directory.error = error
      await model.findRecipient()
      #expect(model.recipient == .problem(.noResult(error)))
    }
    directory.error = nil
    await model.findRecipient()
    #expect(model.recipient == .found(bob.person))
  }

  @Test func aLateAnswerNeverReplacesANewerOne() async throws {
    directory.isSlow = true
    let model = open()
    model.username = "bob"
    let old = Task { await model.findRecipient() }
    try await until("Bob is looked up") { directory.isWaiting(for: "bob") }
    model.username = "carol"
    let new = Task { await model.findRecipient() }
    try await until("Carol is looked up") { directory.isWaiting(for: "carol") }

    directory.answer("carol")
    await new.value
    directory.answer("bob")
    await old.value
    #expect(model.recipient == .found(carol.person))
  }

  @Test func aLateAnswerDoesNotBelongToWhatIsTypedNow() async throws {
    directory.isSlow = true
    let model = open()
    model.username = "bob"
    let old = Task { await model.findRecipient() }
    try await until("Bob is looked up") { directory.isWaiting(for: "bob") }
    model.username = "bobby"
    directory.answer("bob")
    await old.value
    #expect(model.recipient == .notChosen)
  }

  @Test func changingTheUsernameForgetsWhoWasFound() async {
    let model = open()
    model.username = "bob"
    await model.findRecipient()
    model.username = "bo"
    model.amountText = "5"
    model.startReview()
    #expect(model.draft == nil)
    #expect(model.recipient == .problem(.missing))
  }

  // MARK: - Amount

  @Test func anAmountIsOnlyCriticisedOnceItIsComplete() {
    let model = open()
    model.amountEntered()
    #expect(model.amountProblem == nil)
    model.amountText = "0"
    #expect(model.amountProblem == nil)
    model.amountEntered()
    #expect(model.amountProblem == .zero)
    model.amountText = "0.505"
    #expect(model.amountProblem == nil)
    model.startReview()
    #expect(model.amountProblem == .tooManyDecimals)
    model.amountText = "0.50"
    #expect(model.amountProblem == nil)
    #expect(model.amount == usd(50))
  }

  @Test func aMissingAmountIsSaidAtReview() async {
    let model = open()
    model.username = "bob"
    await model.findRecipient()
    model.startReview()
    // Hiding the keyboard, so that the text can be read, must not hide the text too.
    model.amountEntered()
    #expect(model.amountProblem == .empty)
    #expect(model.draft == nil)
  }

  @Test func anOldBalanceIsOnlyAHint() async throws {
    let (model, draft) = try await review("5.01")
    #expect(model.isMore(than: usd(5_00)))
    #expect(!model.isMore(than: usd(5_01)))
    await model.confirm(draft)
    try await phone.untilQuiet()
    #expect(phone.server.movements.map(\.amountMinor) == [5_01])
  }

  // MARK: - Review

  @Test func theReviewedPaymentIsTheOneThatIsSent() async throws {
    let (model, draft) = try await review("12.34")
    #expect(draft.kind == .transfer(to: bob.person))
    #expect(draft.amount == usd(12_34))
    #expect(!model.showsPayment)
    await model.confirm(draft)
    try await phone.untilQuiet()

    let sent = try #require(phone.server.requests.first)
    #expect(phone.server.requests.count == 1)
    #expect(sent.key == draft.id.uuidString)
    #expect(sent.username == "bob")
    #expect(sent.amountMinor == 12_34)
    #expect(model.showsPayment)
    #expect(!model.isOver)
    await phone.payments.dismiss()
    #expect(model.isOver)
    #expect(model.showsPayment, "The form must not come back while the sheet closes")
  }

  @Test func everyTapOnOneReviewIsTheSamePayment() async throws {
    let (model, draft) = try await review()
    model.startReview()
    #expect(model.draft == draft)

    async let first: Void = model.confirm(draft)
    async let second: Void = model.confirm(draft)
    _ = await (first, second)
    try await phone.untilQuiet()
    // Also when the first tap's payment has already finished.
    await model.confirm(draft)
    try await phone.untilQuiet()

    #expect(model.notStarted == nil)
    #expect(phone.server.requests.map(\.key) == [draft.id.uuidString])
  }

  @Test func aChangeMakesANewReview() async throws {
    let (model, old) = try await review()
    model.leaveReview()
    #expect(model.draft == nil)
    model.amountText = "6"
    model.startReview()
    let new = try #require(model.draft)
    #expect(new.id != old.id)
    #expect(new.amount == usd(6_00))
  }

  @Test func approvalIsAnnouncedOnlyAboveTheLimit() async throws {
    let (model, atLimit) = try await review("50")
    #expect(model.approvalLimit(for: atLimit) == nil)
    model.leaveReview()
    model.amountText = "50.01"
    model.startReview()
    let above = try #require(model.draft)
    #expect(model.approvalLimit(for: above) == usd(50_00))
  }

  @Test func reviewCannotBeLeftWhileItIsBeingConfirmed() async throws {
    let (model, draft) = try await review("60")
    phone.approver.meanwhile { await model.leaveReview() }
    phone.approver.answer(.notApproved)
    await model.confirm(draft)
    #expect(model.draft == draft)
    #expect(!model.isConfirming)
  }

  // MARK: - Not started

  @Test(arguments: [
    (ApprovalResult.notApproved, PaymentNotStarted.notApproved), (.noPasscode, .noPasscode),
  ])
  func withoutApprovalNothingIsSent(
    result: ApprovalResult, reason: PaymentNotStarted
  ) async throws {
    let (model, draft) = try await review("60")
    phone.approver.answer(result)
    await model.confirm(draft)
    #expect(model.notStarted == reason)
    #expect(!model.showsPayment)
    #expect(phone.server.requests.isEmpty)

    // The same review can be tried again, and is still the same payment.
    phone.approver.answer(.approved)
    await model.confirm(draft)
    try await phone.untilQuiet()
    #expect(model.notStarted == nil)
    #expect(phone.server.requests.map(\.key) == [draft.id.uuidString])
  }

  @Test func offlineAndAFullPhoneSendNothing() async throws {
    let (model, draft) = try await review()
    phone.network.set(online: false)
    await model.confirm(draft)
    #expect(model.notStarted == .offline)
    phone.network.set(online: true)
    phone.storage.breakSaving()
    await model.confirm(draft)
    #expect(model.notStarted == .notSaved)
    #expect(model.draft == draft)
    #expect(phone.server.requests.isEmpty)
  }

  // MARK: - Another payment

  @Test func anUnfinishedPaymentIsShownUntilItsResultWasSeen() async throws {
    phone.server.plan(.answerLost)
    try await phone.send(1_00, to: carol.person)
    #expect(phone.state == .checking)
    let model = open()
    #expect(model.showsPayment)

    try await phone.wait(.seconds(2))
    #expect(phone.payments.current?.isFinished == true)
    #expect(model.showsPayment)
    #expect(!model.isOver)
    await phone.payments.dismiss()
    #expect(model.isOver)
  }

  @Test func anOldResultDoesNotStandInTheWay() async throws {
    try await phone.send(1_00, to: carol.person)
    let (model, draft) = try await review()
    #expect(!model.showsPayment)
    #expect(!model.isOver)
    await model.confirm(draft)
    #expect(model.showsPayment)
    #expect(phone.payments.current?.id == draft.id)
  }

  /// Reading the saved payment may fail when the app starts. Then the store is the last to know.
  @Test func anUnfinishedPaymentThatOnlyTheStoreKnowsIsShown() async throws {
    let saved = Payment(
      id: UUID(), owner: alice.account, kind: .transfer(to: carol.person), amount: usd(1_00),
      createdAt: .now, state: .sending)
    #expect(try await phone.storage.store.add(saved))
    let (model, draft) = try await review()
    #expect(!model.showsPayment)

    await model.confirm(draft)
    try await phone.untilQuiet()
    #expect(model.showsPayment)
    #expect(phone.payments.current?.id == saved.id)
    #expect(phone.server.movements.map(\.key) == [saved.id.uuidString])
  }
}
