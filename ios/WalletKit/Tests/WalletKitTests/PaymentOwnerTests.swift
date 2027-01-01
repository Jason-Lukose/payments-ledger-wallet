import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")
private let carol = User(username: "carol")

/// Two people use the same phone. Keys belong to one user, so sending Alice's payment as Bob would
/// be a second payment.
@MainActor
struct PaymentOwnerTests {
  let phone: Phone

  init() throws { phone = try Phone(alice, others: [bob, carol]) }

  @Test func alicesPaymentIsNotSentWhileBobIsSignedIn() async throws {
    phone.server.plan(.requestLost)
    let hers = try await phone.send(1, to: carol.person)

    try await phone.signIn(as: bob)
    #expect(phone.payments.current == nil)
    try await phone.wait(.seconds(120))
    #expect(phone.server.requests.count == 1)

    // It doesn't stop him from paying either.
    let his = try await phone.send(2, to: carol.person)
    #expect(phone.server.movements.map(\.user) == [bob.account])

    try await phone.signIn(as: alice)
    #expect(phone.payments.current?.id == hers.id)
    #expect(phone.server.movements.map(\.user) == [bob.account, alice.account])
    #expect(phone.server.movements.map(\.key) == [his, hers].map(\.id.uuidString))
  }

  @Test(arguments: [true, false])
  func signingOutDuringARequestLosesNothing(serverGotIt: Bool) async throws {
    phone.server.plan(.init(work: serverGotIt ? .now : .never, reply: .waits))
    let draft = try await phone.send(1, to: bob.person)

    await phone.signOut()
    #expect(phone.payments.current == nil)
    #expect(!phone.server.isSomeoneWaiting)
    let saved = try #require(try await phone.storage.payment(of: alice.account))
    #expect(!saved.isFinished)

    try await phone.signIn(as: alice)
    #expect(phone.payments.current?.id == draft.id)
    #expect(phone.payments.current?.isFinished == true)
    #expect(phone.server.movements.map(\.key) == [draft.id.uuidString])
  }

  /// The sign-in can also end by itself, for example after 8 hours.
  @Test func anEndedSignInSaysNothingAboutThePayment() async throws {
    phone.server.plan(.answerLost)
    try await phone.send(1, to: bob.person)
    phone.signIn.end()
    try await phone.wait(.seconds(1_200))
    #expect(phone.state == .checking)
    #expect(phone.server.requests.count == 1)
  }

  @Test func nothingStartsAfterSigningOut() async throws {
    let payments = phone.payments
    phone.approver.meanwhile { await payments.stop() }
    await #expect(throws: PaymentNotStarted.signedOut) {
      try await payments.confirm(
        PaymentDraft(.transfer(to: bob.person), amount: usd(50_01)))
    }
    await #expect(throws: PaymentNotStarted.signedOut) {
      try await payments.confirm(PaymentDraft(.deposit, amount: usd(1)))
    }
    #expect(try await phone.storage.payment(of: alice.account) == nil)
  }
}
