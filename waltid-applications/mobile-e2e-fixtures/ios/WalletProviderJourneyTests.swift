import XCTest

/// Shared by both iOS demo UI test targets. Run against the loopback Wallet Provider fixture.
@MainActor
final class WalletProviderJourneyTests: XCTestCase {
    func testColdOfferAndSessionReplacement() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["WALLET_PROVIDER_JOURNEY"] == "1",
                          "Start mobile-e2e-fixtures/wallet_provider.py and enable WALLET_PROVIDER_JOURNEY.")
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        let id = "provider-\(UUID().uuidString)"
        let settings = [
            "WALLET_ID": id, "E2E_WALLET_ID": id,
            "WALLET_SIGNING_PROTECTION_MODE": "disabled",
            "WALLET_PROVIDER_DISPLAY_NAME": "Demo Wallet Provider",
            "WALLET_PROVIDER_BASE_URL": "http://localhost:39206",
            "WALLET_PROVIDER_SERVICE_PATH": "demo.wallet.provider",
        ]
        func select(_ identifier: String) {
            let item = app.descendants(matching: .any).matching(identifier: identifier).firstMatch
            XCTAssertTrue(item.waitForExistence(timeout: 20), identifier)
            item.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        func swipeBack() {
            let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.005, dy: 0.45))
            start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.45)))
        }
        func enter(_ value: String) {
            let field = ui.textInput(identifier: "wallet.provider.session", fallbackLabel: "Session token (optional)")
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            field.typeText(value)
            XCTAssertNotEqual(field.value as? String, value)
        }
        func capture(_ name: String) {
            let attachment = XCTAttachment(screenshot: app.screenshot())
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        func coldOffer() throws {
            app.terminate()
            let link = try XCTUnwrap(URL(string: "openid-credential-offer://?credential_offer_uri=http%3A%2F%2Flocalhost%3A39207%2Foffer-body"))
            guard #available(iOS 16.4, *) else { throw XCTSkip("Cold URL launch requires iOS 16.4.") }
            app.open(link)
            ui.unlockWallet()
            XCTAssertTrue(ui.waitForOfferReview(timeout: 25))
            ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        }

        ui.launch(environment: settings, initializeSigningIdentity: false)
        select("wallet.keySetupEdit.Provider")
        select("wallet.provider.configured")
        select("wallet.provider.add")
        XCTAssertTrue(ui.textInput(identifier: "wallet.provider.name", fallbackLabel: "Provider display name").waitForExistence(timeout: 10))
        capture("provider-custom")
        swipeBack()
        XCTAssertTrue(ui.textInput(identifier: "wallet.provider.session", fallbackLabel: "Session token (optional)").waitForExistence(timeout: 10))
        capture("provider-picker")
        ui.tapButton(identifier: "wallet.provider.back", fallbackLabel: "Back")
        select("wallet.keySetupEdit.Provider")
        XCTAssertTrue(app.descendants(matching: .any)["wallet.provider.none"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.provider.session"].exists)
        select("wallet.provider.configured")
        enter("expired-fixture-session")
        ui.tapButton(identifier: "wallet.provider.continue", fallbackLabel: "Done")
        XCTAssertTrue(app.buttons["wallet.keySetupContinue"].waitForExistence(timeout: 10))
        capture("provider-selected")
        ui.completeKeySetupIfNeeded()
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")

        try coldOffer()
        let rejection = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "Refresh the provider session")).firstMatch
        XCTAssertTrue(rejection.waitForExistence(timeout: 30))
        XCTAssertFalse(app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier BEGINSWITH %@", "issuance-saved-")).firstMatch.exists)
        capture("provider-rejected")

        app.terminate()
        ui.launch(environment: settings)
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        select("wallet.settings.provider")
        XCTAssertTrue(app.buttons["wallet.provider.saveSession"].waitForExistence(timeout: 10))
        capture("provider-settings")
        enter("fixture-session")
        ui.tapButton(identifier: "wallet.provider.saveSession", fallbackLabel: "Save session")
        XCTAssertTrue(app.descendants(matching: .any)
            .matching(NSPredicate(format: "label == %@", "Session settings updated.")).firstMatch.waitForExistence(timeout: 10))

        try coldOffer()
        XCTAssertTrue(app.buttons["issuance-done"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier BEGINSWITH %@", "issuance-saved-")).firstMatch.waitForExistence(timeout: 10))
        capture("provider-receipt")
    }
}
