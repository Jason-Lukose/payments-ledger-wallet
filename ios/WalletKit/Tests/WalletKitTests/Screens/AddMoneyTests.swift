import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")

@MainActor
struct AddMoneyTests {
  let phone: Phone
  let model: AddMoney

  init() throws {
    phone = try Phone(alice)
    model = AddMoney(payments: phone.payments, currency: "USD")
  }

  @Test func addsTheTypedAmount() async throws {
    model.text = "25"
    #expect(await model.confirm())
    try await phone.untilQuiet()
    #expect(phone.server.movements.map(\.amountMinor) == [25_00])
    #expect(model.problem == nil)
  }

  /// The second tap is handled when the first one's payment is already finished.
  @Test func aLateSecondTapPaysOnce() async throws {
    model.text = "25"
    #expect(await model.confirm())
    try await phone.untilQuiet()
    #expect(phone.payments.current?.isFinished == true)
    #expect(await model.confirm())
    try await phone.untilQuiet()
    #expect(phone.server.movements.count == 1)
  }

  @Test func twoTapsAtOncePayOnce() async throws {
    model.text = "25"
    async let first = model.confirm()
    async let second = model.confirm()
    _ = await (first, second)
    try await phone.untilQuiet()
    #expect(phone.server.movements.count == 1)
  }

  /// Nothing was sent for the first amount, so the second one must be what is sent.
  @Test func anotherAmountIsAnotherDraft() async throws {
    phone.network.set(online: false)
    model.text = "25"
    #expect(await !model.confirm())
    #expect(model.problem == .notStarted(.offline))

    phone.network.set(online: true)
    model.text = "30"
    #expect(model.problem == nil)
    #expect(await model.confirm())
    try await phone.untilQuiet()
    #expect(phone.server.movements.map(\.amountMinor) == [30_00])
  }

  @Test func theMaximumIsIncluded() async throws {
    model.text = "1000000.01"
    #expect(await !model.confirm())
    #expect(model.problem == .aboveMaximum)
    #expect(phone.server.requests.isEmpty)

    model.text = "1000000"
    #expect(await model.confirm())
    try await phone.untilQuiet()
    #expect(phone.server.movements.map(\.amountMinor) == [1_000_000_00])
  }

  @Test func refusesWhatIsNotAnAmount() async {
    model.text = "0"
    #expect(await !model.confirm())
    #expect(model.problem == .amount(.zero))
    #expect(phone.server.requests.isEmpty)
  }

  @Test func refusedWhileAnotherPaymentIsUnfinished() async throws {
    phone.server.plan(.answerLost)
    try await phone.payments.confirm(PaymentDraft(.deposit, amount: usd(5_00)))
    try await phone.untilQuiet()
    model.text = "25"
    #expect(await !model.confirm())
    #expect(model.problem == .notStarted(.unfinishedPayment))
  }
}
