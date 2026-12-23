import XCTest

/// Runs the same authenticated file, cancellation and resume journey on both iOS hosts.
@MainActor
final class WalletMigrationUITests: XCTestCase {
    private let app = XCUIApplication()

    private func configuration() async throws -> (environment: [String: String], passphrase: String) {
        let fixture = try await WalletMigrationFixture.load(for: Self.self)
        let walletID = "ui-migration-" + UUID().uuidString
        return (["E2E_WALLET_ID": walletID, "WALLET_ID": walletID,
                 "WALLET_MIGRATION_PROFILES": String(decoding: fixture.profiles, as: UTF8.self),
                 "E2E_MIGRATION_DOCUMENT": fixture.document.base64EncodedString()], fixture.passphrase)
    }

    private func element(_ id: String) -> XCUIElement { app.descendants(matching: .any).matching(identifier: id).firstMatch }
    private func tap(_ id: String) throws {
        let item = element(id)
        XCTAssertTrue(item.waitForExistence(timeout: 15), "Missing " + id)
        if !item.isHittable { app.swipeUp() }
        item.tap()
    }
    private func toggle(_ id: String) throws {
        let item = element(id)
        XCTAssertTrue(item.waitForExistence(timeout: 12))
        XCTAssertTrue(item.isEnabled)
        if !item.isHittable { app.swipeUp() }
        item.coordinate(withNormalizedOffset: CGVector(dx: 0.91, dy: 0.5)).tap()
    }
    private func capture(_ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
    private func unlockFile(passphrase: String) throws {
        try tap("wallet.migrationImport")
        let passwordField = element("wallet.migrationPassword")
        XCTAssertTrue(passwordField.wait(for: \.isHittable, toEqual: true, timeout: 15))
        passwordField.tap()
        if !app.keyboards.firstMatch.waitForExistence(timeout: 3) {
            passwordField.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.5)).tap()
        }
        app.typeText(passphrase)
        try tap("wallet.migrationUnlock")
    }
    private func openReview(passphrase: String) throws {
        try unlockFile(passphrase: passphrase)
        XCTAssertTrue(element("wallet.migrationItem.urn:example:migration:visitor").waitForExistence(timeout: 20))
    }
    private func assertImportSummary(_ summary: String) {
        let row = app.descendants(matching: .any).matching(NSPredicate(
            format: "identifier == %@ AND (label CONTAINS %@ OR value CONTAINS %@)", "wallet.onboardingImport", summary, summary))
        XCTAssertTrue(row.firstMatch.waitForExistence(timeout: 10), "Expected import summary: " + summary)
    }

    private func leaveOnboarding() {
        let close = app.buttons["Close"].firstMatch
        if close.exists { close.tap() } else { app.buttons["Back"].firstMatch.tap() }
    }

    func testEmptyFileOffersNoRestore() throws {
        continueAfterFailure = false
        defer { app.terminate() }
        // Same empty external JWE as MigrationJweInteropTest.readsFixedExternalDocument.
        let empty = "eyJhbGciOiJQQkVTMi1IUzI1NitBMTI4S1ciLCJlbmMiOiJBMTI4R0NNIiwicDJzIjoiQUFFQ0F3UUZCZ2NJQ1FvTERBME9EdyIsInAyYyI6NDA5Nn0.5_q-r-w2McrVTYYjDTlIQmqWpeQb7gGT.AAECAwQFBgcICQoL.ildgpSFzh5PRAHk4oUCOa5kxAuJLKeeeuX_eIxGz6fsRlzXf7Fio_vKeZzkROOH4pKKVfHLG4Vw1mDuicoXPUO26Gcbx9XctNGpt.5CNv5EnW7A9YGPSnrT8_5Q"
        let id = "empty-" + UUID().uuidString
        WalletE2EUI(app: app).launch(environment: [
            "E2E_WALLET_ID": id, "WALLET_ID": id, "E2E_MIGRATION_DOCUMENT": Data(empty.utf8).base64EncodedString()
        ], initializeSigningIdentity: false)
        try tap("wallet.onboardingImport")
        try unlockFile(passphrase: "wallet-fixture-v1")
        XCTAssertTrue(app.staticTexts["This file has no credentials or history this wallet can restore."].waitForExistence(timeout: 15))
        XCTAssertFalse(element("wallet.migrationHistory").exists)
        XCTAssertFalse(element("wallet.migrationApply").exists)
    }

    func testOnboardingSelectionAndSettingsResume() async throws {
        continueAfterFailure = false
        let (environment, passphrase) = try await configuration()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: environment, initializeSigningIdentity: false)
        try tap("wallet.onboardingImport")
        try openReview(passphrase: passphrase)
        XCTAssertFalse(element("wallet.migrationApply").isEnabled)
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "already in this wallet")).firstMatch.exists)
        capture("migration-authenticated-review")
        try toggle("wallet.migrationItem.urn:example:migration:visitor")
        leaveOnboarding()
        assertImportSummary("Choose an encrypted file")
        try tap("wallet.onboardingImport")
        try openReview(passphrase: passphrase)
        XCTAssertFalse(element("wallet.migrationApply").isEnabled)
        try toggle("wallet.migrationItem.urn:example:migration:visitor")
        try toggle("wallet.migrationItem.urn:eudi:pid:wal1874:test")
        try toggle("wallet.migrationHistory")
        XCTAssertTrue(element("wallet.migrationApply").isEnabled)
        try tap("wallet.migrationApply")
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Restored")).firstMatch.waitForExistence(timeout: 15))
        capture("migration-local-result")
        leaveOnboarding()
        assertImportSummary("1 restored · 1 awaiting reissuance")
        try tap("wallet.keySetupEdit.Provider")
        try tap("wallet.provider.none")
        try tap("wallet.provider.continue")
        ui.completeKeySetupIfNeeded()
        XCTAssertTrue(element("wallet.settingsButton").wait(for: \.isHittable, toEqual: true, timeout: 30))
        app.terminate()
        ui.launch(environment: environment)
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        try tap("wallet.settingsMigration")
        let pending = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Pending issuer requests")).firstMatch
        XCTAssertTrue(pending.wait(for: \.isHittable, toEqual: true, timeout: 15))
        XCTAssertTrue(element("wallet.migrationExport").exists)
        XCTAssertTrue(element("wallet.migrationImport").exists)
        pending.tap()
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Visit issuer")).firstMatch.waitForExistence(timeout: 10))
    }

    func testSettingsImportUpdatesHome() async throws {
        continueAfterFailure = false
        let (environment, passphrase) = try await configuration()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: environment)
        XCTAssertTrue(element("wallet.credentials.empty").waitForExistence(timeout: 20))
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        try tap("wallet.settingsMigration")
        try openReview(passphrase: passphrase)
        try toggle("wallet.migrationItem.urn:example:migration:visitor")
        try tap("wallet.migrationApply")
        XCTAssertTrue(app.descendants(matching: .any).matching(
            NSPredicate(format: "label CONTAINS %@", "Restored")).firstMatch.waitForExistence(timeout: 15))
        // Compose returns through the transfer menu before leaving Settings.
        for _ in 0..<3 {
            let settingsBack = element("wallet.settingsBack")
            if settingsBack.exists && settingsBack.isHittable { settingsBack.tap() }
            else if app.buttons["Back"].firstMatch.exists { app.buttons["Back"].firstMatch.tap() }
            else { app.navigationBars.buttons.firstMatch.tap() }
            if element("wallet.settingsButton").waitForExistence(timeout: 2) { break }
        }
        let card = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.credentialCard.")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20))
    }
}
