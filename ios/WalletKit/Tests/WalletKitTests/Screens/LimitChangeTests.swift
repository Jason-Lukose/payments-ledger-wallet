import Foundation
import Testing

@testable import WalletKit

@MainActor
struct LimitChangeTests {
  let approver = FakeApprover()
  let limit: ApprovalLimit
  let model: LimitChange

  init() {
    limit = ApprovalLimit(defaults: .inMemory(), approver: approver)
    model = LimitChange(limit: limit, currency: "USD")
  }

  @Test func loweringDoesNotAsk() async {
    model.text = "20"
    #expect(await model.save())
    #expect(limit.amount == usd(20_00))
    #expect(approver.reasons.isEmpty)
  }

  @Test(arguments: [
    (ApprovalResult.notApproved, ApprovalLimit.NotChanged.notApproved), (.noPasscode, .noPasscode),
  ])
  func withoutApprovalTheLimitStays(
    answer: ApprovalResult, expected: ApprovalLimit.NotChanged
  ) async {
    approver.answer(answer)
    model.text = "80"
    #expect(await !model.save())
    #expect(model.problem == .notChanged(expected))
    #expect(limit.amount == usd(50_00))

    // The explanation is about the old amount, so it goes away while typing.
    model.text = "40"
    #expect(model.problem == nil)
  }

  @Test func raisingAsksOnce() async {
    model.text = "80"
    async let first = model.save()
    async let second = model.save()
    _ = await (first, second)
    #expect(limit.amount == usd(80_00))
    #expect(approver.reasons.count == 1)
  }

  @Test func refusesWhatIsNotAnAmount() async {
    model.text = "1.005"
    #expect(await !model.save())
    #expect(model.problem == .amount(.tooManyDecimals))
    #expect(limit.amount == usd(50_00))
  }
}
