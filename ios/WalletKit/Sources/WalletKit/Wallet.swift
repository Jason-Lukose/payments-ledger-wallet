import Foundation

/// What one signed-in person has on this phone: their payments, account and activity. `SignInModel`
/// makes one at each sign-in and closes it when that sign-in ends.
@MainActor
public final class Wallet {
  public let payments: Payments
  public let account: Account
  public let activity: ActivityList

  private let connectivity: any Connectivity
  private var listener: Task<Void, Never>?

  /// `api` must use the sign-in of the person that `profile` describes.
  init(
    profile: Profile, api: WalletAPI, store: WalletStore, limit: ApprovalLimit,
    connectivity: any Connectivity, timing: RetryTiming
  ) {
    self.connectivity = connectivity
    payments = Payments(
      owner: profile.accountId, api: api, storage: store, limit: limit, approver: limit.approver,
      connectivity: connectivity, timing: timing)
    account = Account(owner: profile.accountId, api: api, store: store)
    activity = ActivityList(owner: profile.accountId, api: api, account: account)
  }

  /// Shows what was saved, and continues an unfinished payment. Also for when the app comes to the
  /// foreground: what already runs isn't started again.
  func resume() async {
    if listener == nil {
      let changes = connectivity.changes()
      listener = Task { [account] in
        // Otherwise the screens would go on saying that there is no connection.
        for await isOnline in changes where isOnline { await account.refresh() }
      }
    }
    await account.load()
    // If this fails, the next time may work. Until then a new payment can't replace the unfinished
    // one: the store refuses it.
    try? await payments.start()
    payments.retryNow()
  }

  /// An unfinished payment stays on the phone, for its owner's next sign-in.
  func close() async {
    listener?.cancel()
    activity.close()
    await payments.stop()
    // If this fails, `SignInModel` deletes it at the next start.
    try? await account.deleteCache()
  }
}
