import XCTest
import WalletSDK
@testable import iosApp

@MainActor
final class WalletKeySetupTests: XCTestCase {
    private typealias Model = WalletIdentityScreenModel
    private func option(_ recovery: String, _ storage: String, _ approval: String) -> Model.SetupOption {
        func value(_ id: String) -> Model.Selection { .init(id: id, title: id, detail: id) }
        return .init(recovery: value(recovery), storage: value(storage), approval: value(approval), restoring: false, perform: {})
    }

    func testImportSummaryUsesReceiptOutcomes() {
        let summary = WalletMigrationView.importSummary
        XCTAssertEqual(summary([.skipped, .conflict, .reissued], nil), "No new credentials restored")
        XCTAssertEqual(summary([.skipped], 0), "No new transactions")
        XCTAssertEqual(summary([.restored], nil), "1 credential restored")
        XCTAssertEqual(summary([.restored, .restored, .conflict], 2), "2 credentials restored · 2 transactions added")
        XCTAssertEqual(summary([.pending], nil), "1 awaiting reissuance")
        XCTAssertEqual(summary([.pending, .restored, .pending], 1), "1 restored · 2 awaiting reissuance · 1 transaction added")
    }

    func testRefreshedOptionsPreferRequestedApprovalAndKeepOriginalHandles() {
        let plain = option("new", "native", "none")
        let protected = option("new", "native", "biometric")
        let database = option("new", "database", "none")
        let unavailable = Model.resolveSetupOption([plain, database], approvalID: "biometric")
        XCTAssertEqual(unavailable?.id, plain.id) // Display-only fallback; approval mismatch blocks creation.
        XCTAssertNotEqual(unavailable?.approval.id, "biometric")
        XCTAssertEqual(Model.resolveSetupOption([plain, protected, database], approvalID: "biometric")?.id, protected.id)
        XCTAssertEqual(Model.resolveSetupOption([plain, protected, database], recoveryID: "new", storageID: "database",
            approvalID: "biometric")?.id, database.id)
        XCTAssertEqual(Model.resolveSetupOption([plain, protected], approvalID: "none")?.id, plain.id)
        XCTAssertNil(Model.resolveSetupOption([], approvalID: "biometric"))
    }

    func testPerUseBiometricsSurviveRestoreWithoutChangingTimedProtection() throws {
        XCTAssertEqual(try WalletDemoSigningProtection(appliedPolicy: .biometricCurrentSet), .biometricPerUse)
        XCTAssertEqual(WalletDemoSigningProtection.biometricPerUse.authorizationPolicy, .biometricCurrentSet)
        XCTAssertEqual(WalletDemoSigningProtection.biometric.authorizationPolicy, .biometricTimedReuse(timeoutSeconds: 10))
        XCTAssertTrue(WalletDemoSigningProtectionMode.required.allows(.biometricPerUse))
        XCTAssertFalse(WalletDemoSigningProtectionMode.disabled.allows(.biometricPerUse))
        XCTAssertEqual(WalletDemoSigningProtectionMode.required.resolve(.biometricPerUse), .biometricPerUse)
        XCTAssertTrue(WalletDemoSigningProtectionMode.required.alternativeAuthorizations.contains(.biometricCurrentSet))
    }

    func testRecoveryFiltersHardwareAndPreservesCompatibleApproval() {
        let options = [option("new", "hardware", "biometric"), option("backup", "native", "biometric"),
            option("backup", "native", "none"), option("backup", "database", "none")]
        let selected = Model.Step.recovery.select(options, selected: options[0], choiceID: "backup")
        XCTAssertEqual(selected.id, options[1].id)
        let storage = Model.Step.storage.options(options, selected: selected)
        XCTAssertEqual(Set(storage.map(\.storage.id)), ["native", "database"])
        let database = Model.Step.storage.select(options, selected: selected, choiceID: "database")
        XCTAssertEqual(database.id, options[3].id)
        XCTAssertEqual(Model.Step.approval.options(options, selected: database).map(\.approval.id), ["none"])
        XCTAssertEqual(Model.Step.approval.select(options, selected: database, choiceID: "biometric").id, database.id)
    }

    func testRestorationRecordsRemainSeparateAndBackPreservesSelection() {
        let options = [option("new", "native", "none"), option("restore:one", "native", "none"), option("restore:two", "native", "none")]
        XCTAssertEqual(Model.Step.recovery.options(options, selected: options[0]).count, 3)
        let restored = Model.Step.recovery.select(options, selected: options[0], choiceID: "restore:two")
        XCTAssertEqual(restored.id, options[2].id)
        XCTAssertEqual(Model.Step.recovery.select(options, selected: restored, choiceID: "new").id, options[0].id)
    }
}
