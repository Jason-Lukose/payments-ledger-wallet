import Foundation
import Testing

@testable import WalletKit

private let alice = User(username: "alice")

@MainActor
struct PaymentObstacleTests {
  let time = FakeTime()
  let server: FakeServer
  let wallet: Wallet

  init() throws {
    server = FakeServer(time: time, people: [alice])
    wallet = Wallet(
      profile: Profile(
        accountId: alice.account, currency: "USD", username: "alice", displayName: "Alice"),
      api: try Phone.api(server, FakeSignIn(alice)),
      store: try WalletStore.open(in: Phone.newFolder()),
      limit: ApprovalLimit(defaults: .inMemory(), approver: FakeApprover()),
      connectivity: FakeConnectivity(), timing: time.timing())
  }

  @Test func offlineUntilTheServerAnswersAgain() async {
    await wallet.account.refresh()
    #expect(wallet.obstacle == nil)
    server.setDown(true)
    await wallet.account.refresh()
    #expect(wallet.obstacle == .offline)
    server.setDown(false)
    await wallet.account.refresh()
    #expect(wallet.obstacle == nil)
  }

  @Test func anUnfinishedPaymentUntilItsResultIsKnown() async throws {
    server.plan(.answerLost)
    try await wallet.payments.confirm(PaymentDraft(.deposit, amount: usd(5_00)))
    try await until("it waits to try again") { time.isSomeoneSleeping }
    #expect(wallet.hasUnfinishedPayment)
    #expect(wallet.obstacle == .unfinishedPayment)

    wallet.payments.retryNow()
    try await until("it is finished") { wallet.payments.current?.isFinished == true }
    // The result may still be on the screen.
    #expect(!wallet.hasUnfinishedPayment)
    #expect(wallet.obstacle == nil)
  }
}
