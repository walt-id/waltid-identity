import Foundation
import WalletSDK
import XCTest

final class CredentialStatusMaintenanceBridgeTests: XCTestCase {
    func testRealSwiftFacadeUsesExistingEncryptedStorageAndRetiresAnOldBinding() async throws {
        let wallet = try await Wallet(configuration: WalletConfiguration(walletID: "status-maintenance-\(UUID())"))
        do {
            let initial = try await wallet.credentialStatusMaintenanceEnrollment()
            XCTAssertEqual(initial?.preference, .off)
            let enabled = try await wallet.setCredentialStatusMaintenance(.enabled)
            let original = try XCTUnwrap(enabled?.binding)
            let finished = try await Wallet.refreshDueStatusesForExistingWallet(binding: original)
            XCTAssertEqual(finished, .finished(checked: 0, unchanged: 0, remaining: 0))

            let paused = try await wallet.reconcileCredentialStatusMaintenance(automaticChecks: false)
            XCTAssertEqual(paused?.preference, .paused)
            XCTAssertNil(paused?.binding)
            let retired = try await Wallet.refreshDueStatusesForExistingWallet(binding: original)
            XCTAssertEqual(retired, .ineligible)

            let interrupted = try await wallet.reconcileCredentialStatusMaintenance(automaticChecks: true)
            XCTAssertEqual(interrupted?.preference, .paused)
            XCTAssertNil(interrupted?.binding)
            let resumed = try await wallet.reconcileCredentialStatusMaintenance(automaticChecks: true, resumePaused: true)
            let replacement = try XCTUnwrap(resumed?.binding)
            XCTAssertNotEqual(replacement, original)
            let staleDelivery = try await Wallet.refreshDueStatusesForExistingWallet(binding: original)
            XCTAssertEqual(staleDelivery, .ineligible)
            let current = try await wallet.credentialStatusMaintenanceEnrollment()
            XCTAssertEqual(current?.binding, replacement)

            let cancelled = Task {
                let updates = await wallet.credentialStatuses
                var iterator = updates.makeAsyncIterator()
                _ = try await iterator.next()
                withUnsafeCurrentTask { $0?.cancel() }
                return try await iterator.next()
            }
            let afterCancellation = try await cancelled.value
            XCTAssertNil(afterCancellation)

            let stream = await wallet.credentialStatuses
            var iterator = stream.makeAsyncIterator()
            let snapshot = try await iterator.next()
            XCTAssertEqual(snapshot?.credentials.count, 0)
            try await wallet.close()
            let end = try await iterator.next()
            XCTAssertNil(end)
            try await wallet.deleteLocalData()
            let absent = try await Wallet.refreshDueStatusesForExistingWallet(binding: replacement)
            XCTAssertEqual(absent, .ineligible)
        } catch {
            try? await wallet.deleteLocalData()
            throw error
        }
    }
}
