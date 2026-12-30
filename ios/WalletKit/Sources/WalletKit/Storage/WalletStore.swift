import Foundation
import SwiftData

public enum StorageProblem: Error, Equatable {
  /// The file is damaged, or from a newer version of the app. It is left as it is, because an
  /// unfinished payment may be inside.
  case cannotOpen
  /// Reading or writing failed, for example because the phone is full.
  case failed
}

/// Where payments are kept. Tests replace it to fail at a chosen step.
protocol PaymentStorage: Sendable {
  func payment(of owner: UUID) async throws(StorageProblem) -> Payment?
  /// Replaces the owner's last payment. Returns false, and changes nothing, if that is unfinished.
  func add(_ payment: Payment) async throws(StorageProblem) -> Bool
  func finish(_ id: UUID, _ outcome: PaymentOutcome) async throws(StorageProblem)
  func removeFinished(_ id: UUID) async throws(StorageProblem)
}

/// Everything the app keeps on disk, apart from tokens. Each row belongs to one person's wallet.
///
/// An actor runs one method at a time, and none of these waits in the middle. So checking for an
/// unfinished payment and saving a new one can't be separated by another tap.
@ModelActor
public actor WalletStore: PaymentStorage {

  public static let defaultFolder = URL.applicationSupportDirectory.appending(path: "Wallet")

  /// Open it once, and use that one everywhere.
  public static func open(in folder: URL = defaultFolder) throws(StorageProblem) -> WalletStore {
    do {
      try prepare(folder)
      let settings = ModelConfiguration(
        url: folder.appending(path: "wallet.store"), cloudKitDatabase: .none)
      let container = try ModelContainer(
        for: StoredPayment.self, StoredSnapshot.self, configurations: settings)
      return WalletStore(modelContainer: container)
    } catch {
      throw .cannotOpen
    }
  }

  /// New files take over both settings from their folder.
  private static func prepare(_ folder: URL) throws {
    let files = FileManager.default
    try files.createDirectory(at: folder, withIntermediateDirectories: true)
    // Not readable after a restart until the phone is unlocked once. Anything stricter would also
    // stop the app from saving a payment's result while the phone is locked.
    try files.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
      ofItemAtPath: folder.path(percentEncoded: false))
    var folder = folder
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try folder.setResourceValues(values)
  }

  // MARK: - Payments

  func payment(of owner: UUID) throws(StorageProblem) -> Payment? {
    try saving { try storedPayment(of: owner)?.payment }
  }

  func add(_ payment: Payment) throws(StorageProblem) -> Bool {
    try saving {
      if let last = try storedPayment(of: payment.owner) {
        guard last.payment.isFinished else { return false }
        modelContext.delete(last)
      }
      modelContext.insert(StoredPayment(payment))
      return true
    }
  }

  func finish(_ id: UUID, _ outcome: PaymentOutcome) throws(StorageProblem) {
    try saving {
      let data = try JSONEncoder().encode(outcome)
      try storedPayment(id)?.outcome = data
    }
  }

  func removeFinished(_ id: UUID) throws(StorageProblem) {
    try saving {
      if let stored = try storedPayment(id), stored.payment.isFinished {
        modelContext.delete(stored)
      }
    }
  }

  private func storedPayment(of owner: UUID) throws -> StoredPayment? {
    try modelContext.fetch(FetchDescriptor(predicate: #Predicate { $0.owner == owner })).first
  }

  private func storedPayment(_ id: UUID) throws -> StoredPayment? {
    try modelContext.fetch(FetchDescriptor(predicate: #Predicate { $0.id == id })).first
  }

  // MARK: - Cache

  func snapshot(of owner: UUID) throws(StorageProblem) -> AccountSnapshot? {
    try saving {
      // Something an older version of the app wrote may be unreadable. Then there is no cache.
      try storedSnapshot(of: owner).flatMap {
        try? JSONDecoder().decode(AccountSnapshot.self, from: $0.data)
      }
    }
  }

  func save(_ snapshot: AccountSnapshot, of owner: UUID) throws(StorageProblem) {
    try saving {
      let data = try JSONEncoder().encode(snapshot)
      if let stored = try storedSnapshot(of: owner) {
        stored.data = data
      } else {
        modelContext.insert(StoredSnapshot(owner: owner, data: data))
      }
    }
  }

  /// For sign-out. Removes the person's balance, activity and completed payment. Any other payment
  /// stays, because they don't know yet how it ended.
  func deleteCache(of owner: UUID) throws(StorageProblem) {
    try saving {
      if let stored = try storedSnapshot(of: owner) {
        modelContext.delete(stored)
      }
      if let stored = try storedPayment(of: owner), case .finished(.done) = stored.payment.state {
        modelContext.delete(stored)
      }
    }
  }

  private func storedSnapshot(of owner: UUID) throws -> StoredSnapshot? {
    try modelContext.fetch(FetchDescriptor(predicate: #Predicate { $0.owner == owner })).first
  }

  // MARK: - Saving

  /// Does all of the work or none of it. Without the rollback, a change that failed to save would be
  /// saved later, together with the next one.
  private func saving<Result>(_ work: () throws -> Result) throws(StorageProblem) -> Result {
    do {
      let result = try work()
      if modelContext.hasChanges {
        try modelContext.save()
      }
      return result
    } catch {
      modelContext.rollback()
      throw .failed
    }
  }
}

/// `WalletStore` keeps at most one per owner. There is no `unique` rule here, because SwiftData would
/// not refuse a second one: it would silently overwrite the first, unfinished or not.
@Model
final class StoredPayment {
  var id: UUID
  var owner: UUID
  /// Nil when adding test money.
  var username: String?
  var displayName: String?
  var amountMinor: Int64
  var currency: String
  var createdAt: Date
  /// Nil until the server has said how it ended.
  var outcome: Data?

  init(_ payment: Payment) {
    id = payment.id
    owner = payment.owner
    if case .transfer(let person) = payment.kind {
      username = person.username
      displayName = person.displayName
    }
    amountMinor = payment.amount.minorUnits
    currency = payment.amount.currency
    createdAt = payment.createdAt
  }

  var payment: Payment {
    // An outcome that can't be read counts as unfinished. Asking again gives the same one.
    let outcome = outcome.flatMap { try? JSONDecoder().decode(PaymentOutcome.self, from: $0) }
    return Payment(
      id: id, owner: owner,
      kind: username.map {
        .transfer(to: Person(username: $0, displayName: displayName ?? $0))
      } ?? .deposit,
      amount: Money(minorUnits: amountMinor, currency: currency), createdAt: createdAt,
      state: outcome.map { .finished($0) } ?? .checking)
  }
}

@Model
final class StoredSnapshot {
  var owner: UUID
  /// An `AccountSnapshot` as JSON. Nothing ever searches inside it.
  var data: Data

  init(owner: UUID, data: Data) {
    self.owner = owner
    self.data = data
  }
}
