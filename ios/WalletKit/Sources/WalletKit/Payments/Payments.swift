import Foundation
import Observation

/// Why a payment was not started. Nothing was saved, and nothing was sent.
public enum PaymentNotStarted: Error, Equatable {
  /// A second tap on the same review. The payment is in `current`.
  case alreadyConfirmed
  /// Until the result of the last payment is known, there can't be another. Someone who isn't sure
  /// often pays again, and the server can't tell that from a second payment.
  case unfinishedPayment
  case offline
  case notApproved
  /// The amount is above the limit, and the phone has no passcode to ask for.
  case noPasscode
  case notSaved
  case signedOut
}

/// The payments of one signed-in person: saved first, then sent with the same key until the server
/// says how they ended.
///
/// The work belongs to this object and not to a screen, so a closed screen changes nothing.
@MainActor @Observable
public final class Payments {

  /// The unfinished payment, or the last one until `dismiss()`.
  public private(set) var current: Payment?

  /// How long after an attempt without an answer the server may still be working on it.
  ///
  /// It handles a transfer in about 20 steps, and gives up on any of them after 15 seconds (ADR
  /// 0010). That is 5 minutes at the very worst. Doubled, because waiting too long does no harm here,
  /// while settling too early could call a payment refused that then succeeds.
  static let serverLimit: Duration = .seconds(10 * 60)
  private static let longestRetryAfter: Duration = .seconds(5 * 60)

  private let owner: UUID
  // `SendModel` reads these two, so that looking someone up and paying them is one sign-in.
  let api: WalletAPI
  let limit: ApprovalLimit
  private let storage: any PaymentStorage
  private let approver: any Approver
  private let connectivity: any Connectivity
  private let timing: RetryTiming

  private var confirming: PaymentDraft.ID?
  private var worker: Task<Void, Never>?
  private var pause: Task<Void, Never>?
  private var listener: Task<Void, Never>?
  private var retryAtOnce = false
  private var stopped = false

  /// `api` must use the sign-in of the person whose wallet `owner` is.
  public convenience init(
    owner: UUID, api: WalletAPI, store: WalletStore, limit: ApprovalLimit,
    approver: any Approver = DeviceOwnerApprover(), connectivity: any Connectivity
  ) {
    self.init(
      owner: owner, api: api, storage: store, limit: limit, approver: approver,
      connectivity: connectivity, timing: .real)
  }

  init(
    owner: UUID, api: WalletAPI, storage: any PaymentStorage, limit: ApprovalLimit,
    approver: any Approver, connectivity: any Connectivity, timing: RetryTiming
  ) {
    self.owner = owner
    self.api = api
    self.storage = storage
    self.limit = limit
    self.approver = approver
    self.connectivity = connectivity
    self.timing = timing
  }

  // MARK: - For screens and app startup

  /// Continues what an earlier run of the app left unfinished. Call it once after sign-in, and again
  /// if it fails.
  public func start() async throws(StorageProblem) {
    if listener == nil, !stopped {
      let changes = connectivity.changes()
      listener = Task { [weak self] in
        for await isOnline in changes where isOnline { self?.retryNow() }
      }
    }
    let saved = try await storage.payment(of: owner)
    guard current == nil, confirming == nil, !stopped, let saved else { return }
    current = saved
    if !saved.isFinished {
      // The app may have stopped before, during or after a request. Nobody knows.
      work(on: saved, mayHaveArrived: true)
    }
  }

  /// Returns once the payment is saved. Its result appears in `current`.
  public func confirm(_ draft: PaymentDraft) async throws(PaymentNotStarted) {
    guard !stopped else { throw .signedOut }
    guard draft.id != confirming, draft.id != current?.id else { throw .alreadyConfirmed }
    guard confirming == nil, current?.isFinished ?? true else { throw .unfinishedPayment }
    guard connectivity.isOnline else { throw .offline }
    confirming = draft.id
    defer { confirming = nil }

    try await approve(draft)
    guard !stopped else { throw .signedOut }

    let payment = Payment(
      id: draft.id, owner: owner, kind: draft.kind, amount: draft.amount, createdAt: .now,
      state: .sending)
    do {
      guard try await storage.add(payment) else { throw PaymentNotStarted.unfinishedPayment }
    } catch let problem as PaymentNotStarted {
      throw problem
    } catch {
      throw .notSaved
    }
    // Signed out in the meantime: it is saved, and continues at the next sign-in.
    guard !stopped else { return }
    current = payment
    work(on: payment, mayHaveArrived: false)
  }

  /// Call this when the app comes to the foreground. A returning network does it by itself.
  public func retryNow() {
    retryAtOnce = true
    pause?.cancel()
  }

  /// The person has seen the result, so it is deleted. An unfinished payment stays.
  public func dismiss() async {
    guard let payment = current, payment.isFinished else { return }
    // If this fails, they see the result once more at the next start.
    try? await storage.removeFinished(payment.id)
    if current?.id == payment.id {
      current = nil
    }
  }

  /// Call this at sign-out. An unfinished payment stays saved, and
  /// continues when its owner signs in again.
  public func stop() async {
    stopped = true
    listener?.cancel()
    worker?.cancel()
    await worker?.value
    current = nil
  }

  // MARK: - Work

  private func approve(_ draft: PaymentDraft) async throws(PaymentNotStarted) {
    guard case .transfer(let person) = draft.kind, limit.needsApproval(draft.amount) else { return }
    switch await approver.approve(
      reason: "Send \(draft.amount.formatted()) to \(person.displayName)")
    {
    case .approved: return
    case .notApproved: throw .notApproved
    case .noPasscode: throw .noPasscode
    }
  }

  private func work(on payment: Payment, mayHaveArrived: Bool) {
    worker = Task { await settle(payment, mayHaveArrived: mayHaveArrived) }
  }

  /// Sends the payment again and again, one attempt at a time, until its result is known and saved.
  private func settle(_ payment: Payment, mayHaveArrived: Bool) async {
    var lastUnknown = mayHaveArrived ? timing.now() : nil
    var failures = 0

    while !Task.isCancelled {
      if retryAtOnce {
        retryAtOnce = false
        failures = 0
      }
      let sentAt = timing.now()
      var retryAfter: Duration?

      switch await send(payment) {
      case .final(let outcome):
        if await finish(payment, outcome) { return }
      case .refusedThisTime(let code):
        // Certain if no earlier attempt can still be running. If one had succeeded before this
        // attempt, then this one wouldn't be refused: people and wallets never disappear.
        let certain = lastUnknown.map { sentAt - $0 >= Self.serverLimit } ?? true
        if certain, await finish(payment, .refused(code)) { return }
      case .notCarriedOut(let wait):
        retryAfter = wait
      case .unknown:
        lastUnknown = timing.now()
      }

      failures += 1
      current?.state = .checking
      await wait(afterFailures: failures, retryAfter: retryAfter)
    }
  }

  private func send(_ payment: Payment) async -> PaymentAnswer {
    do {
      switch payment.kind {
      case .transfer(let person):
        let receipt = try await api.send(payment.amount, to: person.username, key: payment.id)
        return .final(.done(.transfer(receipt)))
      case .deposit:
        let receipt = try await api.deposit(payment.amount, key: payment.id)
        return .final(.done(.deposit(receipt)))
      }
    } catch {
      return PaymentAnswer(error)
    }
  }

  /// False if the result couldn't be saved. Then the payment isn't finished yet: the server will
  /// give the same answer again.
  private func finish(_ payment: Payment, _ outcome: PaymentOutcome) async -> Bool {
    do {
      try await storage.finish(payment.id, outcome)
    } catch {
      return false
    }
    current?.state = .finished(outcome)
    return true
  }

  private func wait(afterFailures failures: Int, retryAfter: Duration?) async {
    // The server would refuse anything sooner, so not even a returning network shortens this.
    let isFixed = retryAfter != nil
    if retryAtOnce, !isFixed { return }

    let time =
      retryAfter.map { max(.seconds(1), min($0, Self.longestRetryAfter)) }
      ?? timing.wait(afterFailures: failures)
    let sleep = Task { [timing] in
      // It only fails when cancelled, which means: go on now.
      _ = try? await timing.sleep(time)
    }
    pause = isFixed ? nil : sleep
    await withTaskCancellationHandler {
      await sleep.value
    } onCancel: {
      sleep.cancel()
    }
    pause = nil
  }
}
