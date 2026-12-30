import Foundation
import Observation

/// A person's balance and newest activity, and when they were read.
public struct AccountSnapshot: Codable, Hashable, Sendable {
  public let balance: Balance
  /// The first page, of all types.
  public let activity: ActivityPage
  /// When the app asked for them, so they are never older than this.
  public let readAt: Date
}

/// The account of one signed-in person. It shows the last known state at once, also without a
/// network, and says how old it is.
@MainActor @Observable
public final class Account {

  public private(set) var snapshot: AccountSnapshot?
  /// Why the last refresh failed. The snapshot is then older than the person may expect.
  public private(set) var problem: APIError?

  private let owner: UUID
  private let api: WalletAPI
  private let store: WalletStore
  private let now: @Sendable () -> Date
  private var refreshing: Task<Void, Never>?
  private var closed = false

  public convenience init(owner: UUID, api: WalletAPI, store: WalletStore) {
    self.init(owner: owner, api: api, store: store, now: { .now })
  }

  init(owner: UUID, api: WalletAPI, store: WalletStore, now: @escaping @Sendable () -> Date) {
    self.owner = owner
    self.api = api
    self.store = store
    self.now = now
  }

  /// Shows what was saved last time.
  public func load() async {
    let saved = try? await store.snapshot(of: owner)
    if snapshot == nil, !closed {
      snapshot = saved
    }
  }

  /// Asks the server. Refreshes run one after the other, so an old answer never replaces a newer one.
  public func refresh() async {
    guard !closed else { return }
    let previous = refreshing
    let task = Task {
      await withTaskCancellationHandler {
        await previous?.value
      } onCancel: {
        previous?.cancel()
      }
      await read()
    }
    refreshing = task
    await task.value
  }

  /// For sign-out: deletes the person's balance and activity from the phone. A refresh that is
  /// running must end first, or it would save them again.
  public func deleteCache() async throws(StorageProblem) {
    closed = true
    refreshing?.cancel()
    await refreshing?.value
    snapshot = nil
    problem = nil
    try await store.deleteCache(of: owner)
  }

  private func read() async {
    guard !closed else { return }
    let readAt = now()
    do {
      let new = AccountSnapshot(
        balance: try await api.balance(of: owner), activity: try await api.activity(of: owner),
        readAt: readAt)
      guard !closed else { return }
      snapshot = new
      problem = nil
      // If this fails, only the next start without a network shows something older.
      try? await store.save(new, of: owner)
    } catch {
      guard !closed else { return }
      problem = error as? APIError ?? .noAnswer
    }
  }
}
