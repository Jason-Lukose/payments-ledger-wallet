import Foundation
import Synchronization
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")

/// The payment's states, and what each answer of the server means. The connection is
/// `FakeServer`, and time moves only when a test says so.
@MainActor
struct PaymentTests {
  let phone: Phone

  init() throws { phone = try Phone(alice, others: [bob]) }

  // MARK: - The plain way through

  @Test func aTransferSendsWhatWasConfirmed() async throws {
    let draft = try await phone.send(2_50, to: bob.person)

    guard case .finished(.done(.transfer(let receipt))) = phone.state else {
      Issue.record("\(String(describing: phone.state))")
      return
    }
    #expect(receipt.amount == usd(2_50))
    #expect(receipt.counterparty == bob.person)
    #expect(phone.payments.current?.id == draft.id)
    #expect(phone.payments.current?.owner == alice.account)
    let request = try #require(phone.server.movements.first)
    #expect(phone.server.requests == [request])
    #expect(request.key == draft.id.uuidString)
    #expect(request.username == "bob")
    #expect(request.amountMinor == 2_50)
  }

  @Test func testMoneyIsAdded() async throws {
    let draft = PaymentDraft(.deposit, amount: usd(100_00))
    try await phone.payments.confirm(draft)
    try await phone.untilQuiet()

    guard case .finished(.done(.deposit(let receipt))) = phone.state else {
      Issue.record("\(String(describing: phone.state))")
      return
    }
    #expect(receipt.amount == usd(100_00))
    #expect(phone.server.movements.map(\.path) == ["/v1/deposits"])
  }

  @Test func thePaymentIsOnDiskBeforeTheFirstRequest() async throws {
    let folder = try #require(phone.folder)
    let onDisk = Mutex<Payment?>(nil)
    phone.server.onPayment { _ in
      // Reads the file as another run of the app would.
      let found = try? await WalletStore.open(in: folder).payment(of: alice.account)
      onDisk.withLock { $0 = found }
    }
    let draft = try await phone.send(2_50, to: bob.person)

    let saved = try #require(onDisk.withLock { $0 })
    #expect(saved.id == draft.id)
    #expect(saved.kind == draft.kind)
    #expect(saved.amount == draft.amount)
    #expect(!saved.isFinished)
  }

  @Test func nothingIsSentUntilSavingHasFinished() async throws {
    let server = phone.server
    let sentTooEarly = Mutex<Int?>(nil)
    phone.storage.beforeAdding {
      // A slow disk. Anything that doesn't wait for it has time to send now.
      for _ in 0..<1_000 { await Task.yield() }
      sentTooEarly.withLock { $0 = server.requests.count }
    }
    try await phone.send(2_50, to: bob.person)
    #expect(sentTooEarly.withLock { $0 } == 0)
    #expect(server.requests.count == 1)
  }

  @Test func aPaymentThatCannotBeSavedIsNotSent() async throws {
    phone.storage.breakSaving()
    await #expect(throws: PaymentNotStarted.notSaved) {
      try await phone.payments.confirm(
        PaymentDraft(.transfer(to: bob.person), amount: usd(1)))
    }
    #expect(phone.server.requests.isEmpty)
    #expect(phone.payments.current == nil)
  }

  @Test func sendingBecomesCheckingAndThenDone() async throws {
    phone.server.plan(.init(work: .never, reply: .waits), .init(reply: .waits))
    try await phone.send(1, to: bob.person)
    #expect(phone.state == .sending)

    phone.server.release()
    try await phone.untilQuiet()
    #expect(phone.state == .checking)

    // Still checking while the second attempt is on its way.
    try await phone.wait(.seconds(1))
    #expect(phone.server.requests.count == 2)
    #expect(phone.state == .checking)

    phone.server.release()
    try await phone.untilQuiet()
    #expect(phone.payments.current?.isFinished == true)
  }

  // MARK: - What each answer means

  @Test(arguments: ["INSUFFICIENT_FUNDS", "CURRENCY_MISMATCH", "SAME_ACCOUNT"])
  func aStoredRefusalIsCertainEvenAfterALostAnswer(code: String) async throws {
    let (person, amount) =
      switch code {
      case "INSUFFICIENT_FUNDS": (bob.person, usd(99_999_999))
      case "CURRENCY_MISMATCH": (bob.person, Money(minorUnits: 1, currency: "EUR"))
      default: (alice.person, usd(1))
      }
    phone.server.plan(.answerLost)
    try await phone.payments.confirm(PaymentDraft(.transfer(to: person), amount: amount))
    try await phone.untilQuiet()
    #expect(phone.state == .checking)

    try await phone.wait(.seconds(1))
    #expect(phone.state == .finished(.refused(try #require(ErrorCode(rawValue: code)))))
    #expect(phone.server.movements.isEmpty)
  }

  @Test func anUnstoredRefusalOfTheFirstAttemptIsCertain() async throws {
    try await phone.send(1, to: Person(username: "nobody", displayName: "Nobody"))
    #expect(phone.state == .finished(.refused(.recipientNotFound)))
    #expect(phone.server.requests.count == 1)
  }

  @Test func anUnstoredRefusalAfterALostAnswerWaitsUntilTheServerMustBeDone() async throws {
    phone.server.plan(.requestLost)
    try await phone.send(1, to: Person(username: "nobody", displayName: "Nobody"))

    try await phone.wait(Payments.serverLimit - .seconds(1))
    #expect(phone.server.requests.count > 10)
    #expect(phone.state == .checking)

    try await phone.wait(.seconds(31))
    #expect(phone.state == .finished(.refused(.recipientNotFound)))
  }

  /// Why the wait above is needed.
  @Test func aSlowEarlierAttemptCanStillSucceedAfterARefusal() async throws {
    let carol = User(username: "carol")
    phone.server.plan(.init(work: .later(.seconds(60)), reply: .lost))
    try await phone.send(1, to: carol.person)
    try await phone.wait(.seconds(40))
    #expect(phone.server.requests.count > 3)
    #expect(phone.state == .checking)

    // She opens her wallet, and only then does the server get to the first request.
    phone.server.signUp(carol)
    phone.server.plan(.refused(404, "RECIPIENT_NOT_FOUND"))
    try await phone.wait(.seconds(60))
    guard case .finished(.done) = phone.state else {
      Issue.record("\(String(describing: phone.state))")
      return
    }
    #expect(phone.server.movements.count == 1)
  }

  @Test func answersThatSayNothingAreFollowedByTheSameRequest() async throws {
    let faults: [FakeServer.Fault] = [
      .requestLost, .answerLost,
      .refused(409, "REQUEST_IN_PROGRESS"), .refused(429, "TOO_MANY_REQUESTS", retryAfter: 1),
      .refused(500, "INTERNAL_ERROR"), .init(reply: .problem(500, "INTERNAL_ERROR")),
      .refused(503, "SERVICE_UNAVAILABLE"), .init(reply: .problem(503, "SERVICE_UNAVAILABLE")),
      .refused(503, "SIGN_IN_UNAVAILABLE"), .refused(401, "UNAUTHENTICATED"),
      .refused(422, "ADDED_NEXT_YEAR"), .init(reply: .problem(422, "ADDED_NEXT_YEAR")),
      .init(work: .never, reply: .text(200, "<html>Welcome</html>")),
      .init(reply: .text(200, "{}")), .init(work: .never, reply: .text(302, "")),
    ]
    for (number, fault) in faults.enumerated() {
      phone.server.plan(fault)
      let before = phone.server.requests.count
      let draft = try await phone.send(Int64(number + 1), to: bob.person)
      #expect(phone.state == .checking, "\(fault)")

      try await phone.wait(.seconds(1))
      guard case .finished(.done) = phone.state else {
        Issue.record("\(fault): \(String(describing: phone.state))")
        return
      }
      let attempts = phone.server.requests[before...]
      #expect(attempts.count == 2, "\(fault)")
      #expect(Set(attempts).count == 1, "\(fault)")
      #expect(phone.server.movements.count { $0.key == draft.id.uuidString } == 1, "\(fault)")
    }
  }

  @Test func everyCodeHasAMeaning() {
    let stored: Set<ErrorCode> = [.insufficientFunds, .currencyMismatch, .sameAccount]
    let notStored: Set<ErrorCode> = [
      .recipientNotFound, .validationFailed, .malformedRequest, .missingHeader, .payloadTooLarge,
      .unsupportedMediaType, .profileRequired, .profileNotAllowed, .notFound, .accountNotFound,
    ]
    let notCarriedOut: Set<ErrorCode> = [.tooManyRequests, .unauthenticated]
    for code in ErrorCode.allCases {
      let expected: PaymentAnswer =
        if stored.contains(code) {
          .final(.refused(code))
        } else if notStored.contains(code) {
          .refusedThisTime(code)
        } else if notCarriedOut.contains(code) {
          .notCarriedOut(retryAfter: nil)
        } else if code == .idempotencyKeyReused {
          .final(.unclear)
        } else {
          .unknown
        }
      #expect(PaymentAnswer(APIError.problem(Problem(status: 400, code: code))) == expected)
    }
    #expect(PaymentAnswer(APIError.noAnswer) == .unknown)
    #expect(PaymentAnswer(APIError.unreadable(status: 200)) == .unknown)
    #expect(PaymentAnswer(APIError.signInNeeded) == .notCarriedOut(retryAfter: nil))
    #expect(PaymentAnswer(CancellationError()) == .unknown)
  }

  @Test func aReusedKeyIsNeitherSuccessNorFailure() async throws {
    phone.server.plan(.answerLost, .refused(422, "IDEMPOTENCY_KEY_REUSED"))
    try await phone.send(1, to: bob.person)
    try await phone.wait(.seconds(1))
    #expect(phone.state == .finished(.unclear))

    try await phone.wait(.seconds(600))
    #expect(phone.server.requests.count == 2)
  }

  // MARK: - When it tries again

  @Test func waitsGrowTo30Seconds() async throws {
    phone.server.chooseFaults { .requestLost }
    try await phone.send(1, to: bob.person)
    try await phone.wait(.seconds(100))
    #expect(phone.time.lengths.prefix(8).map(\.components.seconds) == [1, 2, 4, 8, 16, 30, 30, 30])
  }

  @Test func halfOfEachWaitIsRandom() {
    let timing = FakeTime().timing(random: { $0.lowerBound })
    #expect(timing.wait(afterFailures: 1) == .milliseconds(500))
    #expect(timing.wait(afterFailures: 1_000) == .seconds(15))
  }

  @Test func aRateLimitWaitsAsLongAsTheServerSays() async throws {
    phone.server.plan(.refused(429, "TOO_MANY_REQUESTS", retryAfter: 45))
    try await phone.send(1, to: Person(username: "nobody", displayName: "Nobody"))
    phone.payments.retryNow()
    try await phone.wait(.seconds(44))
    #expect(phone.server.requests.count == 1)

    // The first attempt was certainly not carried out, so this refusal is certain.
    try await phone.wait(.seconds(1))
    #expect(phone.server.requests.count == 2)
    #expect(phone.state == .finished(.refused(.recipientNotFound)))
  }

  @Test func aReturningNetworkOrTheForegroundTriesAtOnce() async throws {
    try await phone.payments.start()
    phone.server.chooseFaults { .requestLost }
    try await phone.send(1, to: bob.person)
    try await phone.wait(.seconds(60))
    let before = phone.server.requests.count

    phone.payments.retryNow()
    try await phone.untilQuiet()
    #expect(phone.server.requests.count == before + 1)
    // And the waits start over.
    #expect(phone.time.lengths.last == .seconds(1))

    phone.network.set(online: false)
    phone.network.set(online: true)
    try await until("the network counts") { phone.server.requests.count == before + 2 }
  }

  @Test func thereIsOnlyOneAttemptAtATime() async throws {
    phone.server.plan(.init(reply: .waits))
    try await phone.send(1, to: bob.person)
    for _ in 0..<5 {
      phone.payments.retryNow()
      try await phone.payments.start()
      for _ in 0..<20 { await Task.yield() }
    }
    #expect(phone.server.requests.count == 1)

    phone.server.release()
    try await phone.untilQuiet()
    #expect(phone.server.mostOpenRequests == 1)
    #expect(phone.server.requests.count == 1)
  }

  // MARK: - Screens

  @Test func aClosedScreenDoesNotStopThePayment() async throws {
    phone.server.plan(.init(reply: .waits))
    let draft = PaymentDraft(.transfer(to: bob.person), amount: usd(1))
    let screen = Task { try await phone.payments.confirm(draft) }
    screen.cancel()
    try await screen.value
    try await phone.untilQuiet()

    phone.server.release()
    try await phone.untilQuiet()
    guard case .finished(.done) = phone.state else {
      Issue.record("\(String(describing: phone.state))")
      return
    }
    #expect(phone.server.requests.count == 1)
  }

  @Test func quickTapsMakeOnePayment() async throws {
    let draft = PaymentDraft(.transfer(to: bob.person), amount: usd(1))
    let payments = phone.payments
    let taps = (1...10).map { _ in
      Task { () -> PaymentNotStarted? in
        do throws(PaymentNotStarted) {
          try await payments.confirm(draft)
          return nil
        } catch { return error }
      }
    }
    var results: [PaymentNotStarted?] = []
    for tap in taps { results.append(await tap.value) }
    try await phone.untilQuiet()
    // A tap that is handled after the payment has already finished.
    await #expect(throws: PaymentNotStarted.alreadyConfirmed) {
      try await phone.payments.confirm(draft)
    }

    #expect(results.count { $0 == nil } == 1)
    #expect(results.count { $0 == .alreadyConfirmed } == 9)
    #expect(phone.server.movements.count == 1)
  }

  @Test func thereIsOnlyOneUnfinishedPayment() async throws {
    phone.server.chooseFaults { .answerLost }
    let first = try await phone.send(1, to: bob.person)
    for kind in [PaymentKind.transfer(to: bob.person), .deposit] {
      await #expect(throws: PaymentNotStarted.unfinishedPayment) {
        try await phone.payments.confirm(PaymentDraft(kind, amount: usd(2)))
      }
    }

    phone.server.chooseFaults(nil)
    try await phone.wait(.seconds(1))
    let second = try await phone.send(3, to: bob.person)
    #expect(phone.server.movements.map(\.key) == [first, second].map(\.id.uuidString))
  }

  /// The rule holds where payments are saved, not only in the object that screens talk to.
  @Test func theStoreRefusesASecondUnfinishedPayment() async throws {
    let store = phone.storage.store
    func payment(_ cents: Int64, owner: User) -> Payment {
      Payment(
        id: UUID(), owner: owner.account, kind: .deposit, amount: usd(cents), createdAt: .now,
        state: .sending)
    }
    let taps = (1...10).map { cents in
      let payment = payment(Int64(cents), owner: alice)
      return Task { try await store.add(payment) ? payment.id : nil }
    }
    var saved: [UUID] = []
    for tap in taps {
      if let id = try await tap.value { saved.append(id) }
    }
    #expect(saved.count == 1)
    #expect(try await store.payment(of: alice.account)?.id == saved.first)
    #expect(try await store.add(payment(1, owner: bob)))

    // Another instance that hasn't loaded anything.
    await #expect(throws: PaymentNotStarted.unfinishedPayment) {
      try await phone.payments.confirm(PaymentDraft(.deposit, amount: usd(1)))
    }
    #expect(phone.server.requests.isEmpty)
  }

  @Test func aSeenResultIsDeleted() async throws {
    phone.server.plan(.answerLost)
    try await phone.send(1, to: bob.person)
    await phone.payments.dismiss()
    #expect(phone.state == .checking)
    #expect(try await phone.storage.payment(of: alice.account) != nil)

    try await phone.wait(.seconds(1))
    await phone.payments.dismiss()
    #expect(phone.payments.current == nil)
    #expect(try await phone.storage.payment(of: alice.account) == nil)
  }
}
