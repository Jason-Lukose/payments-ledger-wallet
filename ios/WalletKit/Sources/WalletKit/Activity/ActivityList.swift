import Foundation
import Observation

/// The activity of one signed-in person, newest first, loaded page by page.
///
/// Only one request runs at a time. Starting again or choosing another filter cancels it, and a
/// cancelled load never changes anything, even if its answer still arrives.
@MainActor @Observable
public final class ActivityList {

  public enum Loading: Sendable {
    /// From the newest entry on.
    case newest
    /// Further back, below what is shown.
    case older
  }

  /// How many pages without anything to show are read before the person is asked whether to go on.
  static let pagesPerStep = 5

  public private(set) var filter = ActivityFilter.all
  public private(set) var loading: Loading?
  /// Why the newest entries couldn't be read. What is shown may then be old.
  public private(set) var problem: APIError?
  /// Why the list doesn't go on below.
  public private(set) var olderProblem: APIError?
  /// Several pages had nothing for this filter. There may be more further back.
  public private(set) var isPaused = false

  /// Nil until the server has answered for this filter.
  private var loaded: [ActivityItem]?
  private var loadedAt: Date?
  /// Nil on the last page. Only valid with the filter that it came from.
  private var cursor: String?

  /// When the newest entries were last asked for, unless that failed.
  private var askedAt: Date?
  private var task: Task<Void, Never>?
  private var isClosed = false

  private let owner: UUID
  private let api: WalletAPI
  private let account: Account
  private let now: @Sendable () -> Date

  init(
    owner: UUID, api: WalletAPI, account: Account, now: @escaping @Sendable () -> Date = { .now }
  ) {
    self.owner = owner
    self.api = api
    self.account = account
    self.now = now
  }

  // MARK: - What to show

  /// Until the server has answered, what was saved on this phone.
  public var items: [ActivityItem] { loaded ?? saved }

  /// Whether `items` is only the saved first page.
  public var isSaved: Bool { loaded == nil && !saved.isEmpty }

  /// When `items` were read.
  public var readAt: Date? { isSaved ? account.snapshot?.readAt : loadedAt }

  public var hasOlder: Bool { cursor != nil }

  private var saved: [ActivityItem] {
    guard !isClosed else { return [] }
    return account.snapshot?.activity.items.filter(filter.includes) ?? []
  }

  // MARK: - What a person does

  /// For when the screen appears or the account was read again, as after a payment. Does nothing if
  /// the list is as new as the account, so coming back from a detail keeps the place in the list.
  public func update() async {
    if let askedAt, (account.snapshot?.readAt ?? .distantPast) <= askedAt { return }
    await reload()
  }

  /// Starts again from the newest. What is shown stays until the answer is there.
  public func reload() async {
    await start(.newest)?.value
  }

  /// Does nothing while something else is loading, or at the end.
  public func loadOlder() async {
    guard loading == nil, hasOlder else { return }
    await start(.older)?.value
  }

  /// Takes effect at once: nothing of the old filter remains.
  public func choose(_ filter: ActivityFilter) {
    guard filter != self.filter else { return }
    self.filter = filter
    forget()
    start(.newest)
  }

  public func detail(of item: ActivityItem) -> ActivityDetail {
    ActivityDetail(item: item, api: api)
  }

  /// For sign-out. Nothing is loaded or shown after this.
  func close() {
    isClosed = true
    task?.cancel()
    loading = nil
    forget()
  }

  // MARK: - Loading

  private func forget() {
    loaded = nil
    loadedAt = nil
    cursor = nil
    askedAt = nil
    problem = nil
    olderProblem = nil
    isPaused = false
  }

  @discardableResult
  private func start(_ kind: Loading) -> Task<Void, Never>? {
    guard !isClosed else { return nil }
    task?.cancel()
    loading = kind
    olderProblem = nil
    isPaused = false
    if kind == .newest {
      problem = nil
      askedAt = now()
    }
    // A task of its own: a row that scrolls off the screen must not cancel the page it asked for.
    let task = Task { await load() }
    self.task = task
    return task
  }

  /// Reads pages until there is something new to show, but not without limit: a page can be empty
  /// although more follow.
  private func load() async {
    do {
      for _ in 0..<Self.pagesPerStep {
        let isNewest = loading == .newest
        let page = try await api.activity(
          of: owner, types: filter.types, after: isNewest ? nil : cursor)
        guard !Task.isCancelled else { return }

        let found = isNewest ? showNewest(page) : append(page)
        if found || !hasOlder {
          loading = nil
          return
        }
        loading = .older
      }
      loading = nil
      isPaused = true
    } catch {
      guard !Task.isCancelled else { return }
      let reason = error as? APIError ?? .noAnswer
      if loading == .newest {
        problem = reason
        // So that `update` tries again.
        askedAt = loadedAt
      } else {
        olderProblem = reason
      }
      loading = nil
    }
  }

  private func showNewest(_ page: ActivityPage) -> Bool {
    loaded = []
    loadedAt = askedAt
    return append(page)
  }

  /// Returns whether anything was new. The server doesn't repeat entries, but if it ever did, the
  /// same payment shown twice would look like paying twice.
  private func append(_ page: ActivityPage) -> Bool {
    let shown = loaded ?? []
    var known = Set(shown.map(\.id))
    let new = page.items.filter { known.insert($0.id).inserted }
    loaded = shown + new
    cursor = page.nextCursor
    return !new.isEmpty
  }
}
