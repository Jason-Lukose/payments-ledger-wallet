import Foundation
import Observation

/// One line of activity, and what the server knows about the transfer or hold behind it.
@MainActor @Observable
public final class ActivityDetail {

  public enum State: Equatable, Sendable {
    /// There is no transfer or hold, as for a deposit. The line itself is everything.
    case nothingMore
    case loading
    case transfer(TransferDetails)
    case hold(HoldDetails)
    case notFound
    case failed(APIError)
  }

  public let item: ActivityItem
  public private(set) var state: State

  private let api: WalletAPI

  init(item: ActivityItem, api: WalletAPI) {
    self.item = item
    self.api = api
    state = item.transferId == nil && item.holdId == nil ? .nothingMore : .loading
  }

  /// Also for "Try again". Call it from a task of the screen: when that is cancelled, because the
  /// screen is gone, nothing changes any more.
  public func load() async {
    switch state {
    case .nothingMore, .transfer, .hold: return
    case .loading, .notFound, .failed: state = .loading
    }
    let result: State
    do {
      if let id = item.transferId {
        result = .transfer(try await api.transfer(id))
      } else if let id = item.holdId {
        result = .hold(try await api.hold(id))
      } else {
        return
      }
    } catch APIError.problem(let problem) where problem.code == .notFound {
      result = .notFound
    } catch {
      result = .failed(error as? APIError ?? .noAnswer)
    }
    guard !Task.isCancelled else { return }
    state = result
  }
}

extension TransferDetails {
  /// Nil for the recipient, who must not learn of it, and if there was none.
  public var fee: Money? {
    guard direction == .sent, let feeMinor, feeMinor != 0 else { return nil }
    return Money(minorUnits: feeMinor, currency: currency)
  }

  public func amount(of event: HistoryEvent) -> Money {
    Money(minorUnits: event.amountMinor, currency: currency)
  }
}

extension HoldDetails {
  /// Nil until the money was taken.
  public var captured: Money? {
    capturedMinor.map { Money(minorUnits: $0, currency: currency) }
  }

  public func amount(of event: HistoryEvent) -> Money {
    Money(minorUnits: event.amountMinor, currency: currency)
  }
}
