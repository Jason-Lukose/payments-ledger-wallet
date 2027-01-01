import Foundation
import Testing

@testable import WalletKit

struct WalletStoreTests {
  @Test func theFolderIsProtectedAndNotBackedUp() async throws {
    let folder = Phone.newFolder()
    let store = try WalletStore.open(in: folder)
    let payment = Payment(
      id: UUID(), owner: UUID(), kind: .deposit, amount: usd(1), createdAt: .now, state: .sending)
    #expect(try await store.add(payment))

    let values = try folder.resourceValues(forKeys: [.isExcludedFromBackupKey])
    #expect(values.isExcludedFromBackup == true)
    let files = try FileManager.default.contentsOfDirectory(atPath: folder.path())
    #expect(files.contains("wallet.store"))
    #if os(iOS) && !targetEnvironment(simulator)
      for file in files {
        let attributes = try FileManager.default.attributesOfItem(
          atPath: folder.appending(path: file).path())
        #expect(
          attributes[.protectionKey] as? FileProtectionType
            == .completeUntilFirstUserAuthentication, "\(file)")
      }
    #endif
  }

  @Test func aDamagedFileIsReportedAndKept() throws {
    let folder = Phone.newFolder()
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    let file = folder.appending(path: "wallet.store")
    let damaged = Data(repeating: 7, count: 10_000)
    try damaged.write(to: file)

    #expect(throws: StorageProblem.cannotOpen) { try WalletStore.open(in: folder) }
    #expect(try Data(contentsOf: file) == damaged)
  }
}
