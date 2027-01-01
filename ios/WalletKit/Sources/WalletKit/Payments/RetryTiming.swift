/// Time and chance, so that tests can replace both.
struct RetryTiming: Sendable {
  /// Time since some fixed moment. It continues while the phone sleeps, and nobody can set it, as
  /// they can the date.
  var now: @Sendable () -> Duration
  var sleep: @Sendable (Duration) async throws -> Void
  var random: @Sendable (ClosedRange<Int>) -> Int

  static let real: RetryTiming = {
    let clock = ContinuousClock()
    let start = clock.now
    return RetryTiming(
      now: { start.duration(to: clock.now) },
      sleep: { try await clock.sleep(for: $0) },
      random: { Int.random(in: $0) })
  }()

  /// Up to 1 second after the first failure, then 2, 4 and so on, but never more than 30. Half of it
  /// is random, so that many phones don't all return at the same moment after an outage.
  func wait(afterFailures failures: Int) -> Duration {
    let ceiling = min(30_000, 1_000 << min(max(failures - 1, 0), 5))
    return .milliseconds(random(ceiling / 2...ceiling))
  }
}
