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

/// Everything the app keeps on disk, apart from tokens and settings. Payments are in a database, and
/// the cache is one file per person, so that deleting it leaves nothing behind. A database keeps
/// deleted rows in its files for a while.
///
/// An actor runs one method at a time, and none of these waits in the middle. So checking for an
/// unfinished payment and saving a new one can't be separated by another tap.
public actor WalletStore: PaymentStorage, ModelActor {

  public static let defaultFolder = URL.applicationSupportDirectory.appending(path: "Wallet")

  public nonisolated let modelContainer: ModelContainer
  public nonisolated let modelExecutor: any ModelExecutor
  private let folder: URL

  private init(modelContainer: ModelContainer, folder: URL) {
    self.modelContainer = modelContainer
    modelExecutor = DefaultSerialModelExecutor(modelContext: ModelContext(modelContainer))
    self.folder = folder
  }

  /// Open it once, and use that one everywhere.
  public static func open(in folder: URL = defaultFolder) throws(StorageProblem) -> WalletStore {
    do {
      try prepare(folder)
      let settings = ModelConfiguration(
        url: folder.appending(path: "wallet.store"), cloudKitDatabase: .none)
      let container = try ModelContainer(
        for: StoredPayment.self, configurations: settings)
      return WalletStore(modelContainer: container, folder: folder)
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

  func snapshot(of owner: UUID) -> AccountSnapshot? {
    // Something an older version of the app wrote may be unreadable. Then there is no cache.
    guard let data = try? Data(contentsOf: cacheFile(of: owner)) else { return nil }
    return try? JSONDecoder().decode(AccountSnapshot.self, from: data)
  }

  func save(_ snapshot: AccountSnapshot, of owner: UUID) throws(StorageProblem) {
    do {
      // Atomic: the app may be killed halfway. That writes a new file somewhere else first, so the
      // folder's protection doesn't apply by itself.
      try JSONEncoder().encode(snapshot).write(
        to: cacheFile(of: owner),
        options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    } catch {
      throw .failed
    }
  }

  /// For sign-out. Removes the person's balance, activity and completed payment. Any other payment
  /// stays, because they don't know yet how it ended.
  func deleteCache(of owner: UUID) throws(StorageProblem) {
    do {
      try FileManager.default.removeItem(at: cacheFile(of: owner))
    } catch CocoaError.fileNoSuchFile {
      // Nothing was ever read, for example because the phone was offline.
    } catch {
      throw .failed
    }
    try saving {
      if let stored = try storedPayment(of: owner), case .finished(.done) = stored.payment.state {
        modelContext.delete(stored)
      }
    }
  }

  /// For a start without a sign-in: the app may have been killed in the middle of a sign-out.
  func deleteAllCaches() {
    let files = try? FileManager.default.contentsOfDirectory(
      at: folder, includingPropertiesForKeys: nil)
    for file in files ?? [] where file.pathExtension == "json" {
      try? FileManager.default.removeItem(at: file)
    }
  }

  private func cacheFile(of owner: UUID) -> URL {
    folder.appending(path: "account-\(owner).json")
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
