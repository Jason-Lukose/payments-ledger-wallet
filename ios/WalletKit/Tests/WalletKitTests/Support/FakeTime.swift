import Foundation
import Synchronization

@testable import WalletKit

/// Time that only moves when a test says so.
final class FakeTime: Sendable {
  private struct Sleeper {
    let id: UUID
    let length: Duration
    let end: Duration
    let continuation: CheckedContinuation<Void, any Error>
  }

  private struct State {
    var now: Duration = .zero
    var sleepers: [Sleeper] = []
    var lengths: [Duration] = []
  }

  private let state = Mutex(State())

  var now: Duration { state.withLock { $0.now } }
  var isSomeoneSleeping: Bool { state.withLock { !$0.sleepers.isEmpty } }
  var nextEnd: Duration? { state.withLock { $0.sleepers.map(\.end).min() } }
  /// Every sleep so far.
  var lengths: [Duration] { state.withLock { $0.lengths } }

  func sleep(_ length: Duration) async throws {
    let id = UUID()
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation {
        (continuation: CheckedContinuation<Void, any Error>) in
        state.withLock { state in
          guard !Task.isCancelled else {
            continuation.resume(throwing: CancellationError())
            return
          }
          state.lengths.append(length)
          state.sleepers.append(
            Sleeper(
              id: id, length: length, end: state.now + length, continuation: continuation))
        }
      }
    } onCancel: {
      state.withLock { state in
        guard let index = state.sleepers.firstIndex(where: { $0.id == id }) else { return }
        state.sleepers.remove(at: index).continuation.resume(throwing: CancellationError())
      }
    }
  }

  func move(to time: Duration) {
    state.withLock { state in
      state.now = max(state.now, time)
      let now = state.now
      state.sleepers.filter { $0.end <= now }.forEach { $0.continuation.resume() }
      state.sleepers.removeAll { $0.end <= now }
    }
  }

  /// Waits are as long as they can be, unless a test chooses otherwise.
  func timing(random: @escaping @Sendable (ClosedRange<Int>) -> Int = { $0.upperBound })
    -> RetryTiming
  {
    RetryTiming(now: { self.now }, sleep: { try await self.sleep($0) }, random: random)
  }
}
