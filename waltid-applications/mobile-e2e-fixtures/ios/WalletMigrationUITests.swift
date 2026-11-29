import XCTest

/// Runs the same authenticated file, cancellation and resume journey on both iOS hosts.
@MainActor
final class WalletMigrationUITests: XCTestCase {
    func testOnboardingSelectionAndSettingsResume() async throws {
        guard ProcessInfo.processInfo.environment["WALLET_MIGRATION_INTEROP"] == "1" else {
            throw XCTSkip("Run the controlled migration fixture and Android producer")
        }
        continueAfterFailure = false
        let port = ProcessInfo.processInfo.environment["WALLET_MIGRATION_FIXTURE_PORT"] ?? "18740"
        let base = URL(string: "http://127.0.0.1:\(port)")!
        func get(_ path: String) async throws -> Data {
            let (data, response) = try await URLSession.shared.data(from: base.appendingPathComponent(path))
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw CocoaError(.fileReadUnknown) }
            return data
        }
        let credentials = try JSONDecoder().decode([String: String].self, from: await get("interop"))
        let passphrase = try XCTUnwrap(credentials["passphrase"])
        let walletID = "ui-migration-" + UUID().uuidString
        let environment = ["E2E_WALLET_ID": walletID, "WALLET_ID": walletID,
                           "WALLET_MIGRATION_PROFILES": String(decoding: try await get("profiles"), as: UTF8.self),
                           "E2E_MIGRATION_DOCUMENT": try await get("interop/kotlin").base64EncodedString()]
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        func element(_ id: String) -> XCUIElement { app.descendants(matching: .any).matching(identifier: id).firstMatch }
        func tap(_ id: String) throws {
            let item = element(id)
            XCTAssertTrue(item.waitForExistence(timeout: 15), "Missing " + id)
            if !item.isHittable { app.swipeUp() }
            item.tap()
        }
        func toggle(_ id: String) throws {
            let item = element(id)
            XCTAssertTrue(item.waitForExistence(timeout: 12))
            XCTAssertTrue(item.isEnabled)
            if !item.isHittable { app.swipeUp() }
            item.coordinate(withNormalizedOffset: CGVector(dx: 0.91, dy: 0.5)).tap()
        }
        func capture(_ name: String) {
            let attachment = XCTAttachment(screenshot: app.screenshot())
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        func openReview() throws {
            try tap("wallet.onboardingImport")
            try tap("wallet.migrationImport")
            let passwordField = element("wallet.migrationPassword")
            XCTAssertTrue(passwordField.waitForExistence(timeout: 12))
            passwordField.tap()
            passwordField.typeText(passphrase)
            try tap("wallet.migrationUnlock")
            XCTAssertTrue(element("wallet.migrationItem.value-0").waitForExistence(timeout: 20))
        }
        func leaveOnboarding() {
            let close = app.buttons["Close"].firstMatch
            if close.exists { close.tap() } else { app.buttons["Back"].firstMatch.tap() }
        }
        ui.launch(environment: environment, initializeSigningIdentity: false)
        try openReview()
        XCTAssertFalse(element("wallet.migrationApply").isEnabled)
        capture("migration-authenticated-review")
        try toggle("wallet.migrationItem.value-0")
        leaveOnboarding()
        try openReview()
        XCTAssertFalse(element("wallet.migrationApply").isEnabled)
        try toggle("wallet.migrationItem.value-0")
        try toggle("wallet.migrationItem.reference-0")
        try toggle("wallet.migrationHistory")
        XCTAssertTrue(element("wallet.migrationApply").isEnabled)
        try tap("wallet.migrationApply")
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Restored")).firstMatch.waitForExistence(timeout: 15))
        capture("migration-local-result")
        leaveOnboarding()
        ui.completeKeySetupIfNeeded()
        app.terminate()
        ui.launch(environment: environment)
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        try tap("wallet.settingsMigration")
        XCTAssertTrue(element("wallet.migrationExport").exists)
        XCTAssertTrue(element("wallet.migrationImport").exists)
        let pending = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Pending issuer requests")).firstMatch
        XCTAssertTrue(pending.waitForExistence(timeout: 15))
        pending.tap()
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Visit issuer")).firstMatch.waitForExistence(timeout: 10))
    }
}
