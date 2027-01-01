import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")

/// The app is killed at each step. A new instance with the same disk must end with one payment, sent
/// with the same key.
@MainActor
struct PaymentRestartTests {
  let phone: Phone

  init() throws { phone = try Phone(alice, others: [bob]) }

  private func expectOnePayment(_ id: UUID, attempts: Int) {
    guard case .finished(.done) = phone.state else {
      Issue.record("\(String(describing: phone.state))")
      return
    }
    #expect(phone.payments.current?.id == id)
    #expect(phone.server.movements.map(\.key) == [id.uuidString])
    #expect(phone.server.requests.count == attempts)
    #expect(Set(phone.server.requests).count == 1)
  }

  @Test func afterSaving() async throws {
    let payment = Payment(
      id: UUID(), owner: alice.account, kind: .transfer(to: bob.person), amount: usd(1),
      createdAt: .now, state: .sending)
    #expect(try await phone.storage.add(payment))

    try await phone.killAndReopen()
    expectOnePayment(payment.id, attempts: 1)
  }

  @Test func duringTheRequest() async throws {
    phone.server.plan(.init(work: .never, reply: .waits))
    let draft = try await phone.send(1, to: bob.person)
    #expect(phone.server.movements.isEmpty)

    try await phone.killAndReopen()
    expectOnePayment(draft.id, attempts: 2)
  }

  @Test func afterTheServerCommittedButBeforeTheAnswer() async throws {
    phone.server.plan(.init(reply: .waits))
    let draft = try await phone.send(1, to: bob.person)
    #expect(phone.server.movements.count == 1)

    try await phone.killAndReopen()
    expectOnePayment(draft.id, attempts: 2)
  }

  @Test func afterTheAnswerButBeforeItIsSaved() async throws {
    phone.server.onPayment { [storage = phone.storage] _ in storage.breakSaving() }
    let draft = try await phone.send(1, to: bob.person)
    #expect(phone.server.movements.count == 1)
    #expect(phone.state == .checking)

    phone.server.onPayment { _ in }
    try await phone.killAndReopen()
    expectOnePayment(draft.id, attempts: 2)
  }

  @Test func whileWaitingToTryAgain() async throws {
    phone.server.plan(.answerLost)
    let draft = try await phone.send(1, to: bob.person)

    try await phone.killAndReopen()
    expectOnePayment(draft.id, attempts: 2)
  }

  @Test func aResultThatNobodySawIsShownAgain() async throws {
    let draft = try await phone.send(1, to: bob.person)
    try await phone.killAndReopen()
    expectOnePayment(draft.id, attempts: 1)
  }

  /// The attempt before the restart may still be running on the server.
  @Test func anUnstoredRefusalAfterARestartIsNotCertain() async throws {
    let nobody = Person(username: "nobody", displayName: "Nobody")
    phone.server.plan(.init(reply: .waits))
    try await phone.send(1, to: nobody)

    try await phone.killAndReopen()
    #expect(phone.state == .checking)
    try await phone.wait(Payments.serverLimit + .seconds(30))
    #expect(phone.state == .finished(.refused(.recipientNotFound)))
  }

  /// With a file that is really closed and opened again.
  @Test func aNewStoreOverTheSameFileFindsThePayment() async throws {
    let folder = Phone.newFolder()
    let draft = PaymentDraft(.transfer(to: bob.person), amount: usd(9_007_199_254_740_993))
    let payment = Payment(
      id: draft.id, owner: alice.account, kind: draft.kind, amount: draft.amount,
      createdAt: .now, state: .checking)
    do {
      #expect(try await WalletStore.open(in: folder).add(payment))
    }
    #expect(try await WalletStore.open(in: folder).payment(of: alice.account) == payment)
  }
}
