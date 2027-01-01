import Foundation
import LocalAuthentication
import Testing

@testable import WalletKit

private let alice = User(username: "alice")
private let bob = User(username: "bob")

@MainActor
struct ApprovalTests {
  let phone: Phone

  init() throws { phone = try Phone(alice, others: [bob]) }

  private func confirm(_ kind: PaymentKind, _ cents: Int64) async throws {
    try await phone.payments.confirm(PaymentDraft(kind, amount: usd(cents)))
    try await phone.untilQuiet()
  }

  @Test func onlyMoreThanTheLimitNeedsApproval() async throws {
    try await confirm(.transfer(to: bob.person), 50_00)
    #expect(phone.approver.reasons.isEmpty)

    try await confirm(.transfer(to: bob.person), 50_01)
    #expect(phone.approver.reasons.count == 1)
    #expect(phone.approver.reasons.first?.contains("50") == true)
    #expect(phone.approver.reasons.first?.contains("Bob") == true)
    #expect(phone.server.movements.map(\.amountMinor) == [50_00, 50_01])
  }

  @Test func addingTestMoneyNeverNeedsApproval() async throws {
    try await confirm(.deposit, 1_000_00)
    #expect(phone.approver.reasons.isEmpty)
  }

  @Test(arguments: [
    (ApprovalResult.notApproved, PaymentNotStarted.notApproved), (.noPasscode, .noPasscode),
  ])
  func withoutApprovalNothingIsSaved(
    result: ApprovalResult, expected: PaymentNotStarted
  ) async throws {
    phone.approver.answer(result)
    await #expect(throws: expected) { try await confirm(.transfer(to: bob.person), 50_01) }
    #expect(try await phone.storage.payment(of: alice.account) == nil)
    #expect(phone.server.requests.isEmpty)
    #expect(phone.payments.current == nil)

    // Smaller amounts still work, without a question.
    try await confirm(.transfer(to: bob.person), 50_00)
    #expect(phone.server.movements.count == 1)
  }

  @Test func nothingIsSavedOrSentWhileAsking() async throws {
    let storage = phone.storage
    let payments = phone.payments
    let server = phone.server
    phone.approver.meanwhile {
      #expect(server.requests.isEmpty)
      let saved = try? await storage.payment(of: alice.account)
      #expect(saved == nil)
      // Another payment can't slip in under this approval.
      await #expect(throws: PaymentNotStarted.unfinishedPayment) {
        try await payments.confirm(
          PaymentDraft(.transfer(to: bob.person), amount: usd(1)))
      }
    }
    try await confirm(.transfer(to: bob.person), 60_00)
    #expect(phone.server.movements.map(\.amountMinor) == [60_00])
  }

  @Test func theLimitIsKeptAndOnlyRaisingItNeedsApproval() async throws {
    let defaults = UserDefaults.inMemory()
    let limit = ApprovalLimit(defaults: defaults, approver: phone.approver)
    #expect(limit.amount == usd(50_00))

    try await limit.change(to: usd(10_00))
    #expect(phone.approver.reasons.isEmpty)
    #expect(limit.needsApproval(usd(10_01)))
    #expect(!limit.needsApproval(usd(10_00)))

    phone.approver.answer(.notApproved)
    await #expect(throws: ApprovalLimit.NotChanged.notApproved) {
      try await limit.change(to: usd(10_01))
    }
    phone.approver.answer(.noPasscode)
    await #expect(throws: ApprovalLimit.NotChanged.noPasscode) {
      try await limit.change(to: usd(10_01))
    }
    #expect(limit.amount == usd(10_00))

    phone.approver.answer(.approved)
    try await limit.change(to: usd(100_00))
    #expect(
      ApprovalLimit(defaults: defaults, approver: phone.approver).amount == usd(100_00))
  }

  @Test func anotherCurrencyAlwaysNeedsApproval() {
    #expect(phone.limit.needsApproval(Money(minorUnits: 1, currency: "EUR")))
  }

  @Test func onlyAMissingPasscodeIsReportedAsOne() {
    #expect(DeviceOwnerApprover.result(of: LAError(.passcodeNotSet)) == .noPasscode)
    for code in [LAError.userCancel, .appCancel, .systemCancel, .authenticationFailed] {
      #expect(DeviceOwnerApprover.result(of: LAError(code)) == .notApproved)
    }
  }
}
