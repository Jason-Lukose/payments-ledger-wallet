import Dispatch
import Network
import Synchronization

/// Whether the phone has a network. Only a hint: a network can be there and lead nowhere. It decides
/// when to try, and never what happened to a payment.
public protocol Connectivity: Sendable {
  var isOnline: Bool { get }
  /// The new value, each time it changes.
  func changes() -> AsyncStream<Bool>
}

public final class NetworkConnectivity: Connectivity {

  private struct State {
    // Until iOS says otherwise. A wrong yes only means a request that fails.
    var isOnline = true
    var listeners: [AsyncStream<Bool>.Continuation] = []
  }

  private let state = Mutex(State())
  private let monitor = NWPathMonitor()

  public init() {
    monitor.pathUpdateHandler = { [weak self] path in
      self?.update(isOnline: path.status != .unsatisfied)
    }
    monitor.start(queue: DispatchQueue(label: "connectivity"))
  }

  deinit {
    monitor.cancel()
    state.withLock { $0.listeners.forEach { $0.finish() } }
  }

  public var isOnline: Bool { state.withLock { $0.isOnline } }

  public func changes() -> AsyncStream<Bool> {
    let (stream, continuation) = AsyncStream.makeStream(of: Bool.self)
    state.withLock { $0.listeners.append(continuation) }
    return stream
  }

  func update(isOnline: Bool) {
    state.withLock { state in
      guard state.isOnline != isOnline else { return }
      state.isOnline = isOnline
      // A listener that has stopped is dropped here.
      state.listeners.removeAll { listener in
        if case .terminated = listener.yield(isOnline) { true } else { false }
      }
    }
  }
}
