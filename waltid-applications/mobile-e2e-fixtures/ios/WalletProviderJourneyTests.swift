#if canImport(TestHelpers)
import TestHelpers
#endif
import UIKit
import XCTest

/// Shared by both iOS demo UI test targets. Run against the coordinated Enterprise mobile fixture.
@MainActor
final class WalletProviderJourneyTests: XCTestCase {
    func testColdOfferAndSessionReplacement() async throws {
        guard let address = ProcessInfo.processInfo.environment["ENTERPRISE_MOBILE_FIXTURE_BASE_URL"] else {
            throw XCTSkip("Requires the Enterprise mobile fixture")
        }
        let fixture = EnterpriseMobileFixture(baseURL: try XCTUnwrap(URL(string: address)))
        let scenarios = try await fixture.scenarios()
        let scenario = try XCTUnwrap(scenarios.first { $0.id == "enterprise-mdl-wallet-provider" })
        let provider = try await fixture.walletProvider(platform: .ios)
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        let id = "provider-\(UUID().uuidString)"
        let settings = [
            "WALLET_ID": id, "E2E_WALLET_ID": id,
            "WALLET_SIGNING_PROTECTION_MODE": "disabled",
            "WALLET_PROVIDER_DISPLAY_NAME": "Demo Wallet Provider",
            "WALLET_PROVIDER_BASE_URL": provider.baseURL,
            "WALLET_PROVIDER_SERVICE_PATH": provider.servicePath,
        ]
        func reopen() {
            app.terminate()
            ui.launch(environment: settings, initializeSigningIdentity: false)
            XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")
        }
        func select(_ identifier: String) {
            let item = app.descendants(matching: .any).matching(identifier: identifier).firstMatch
            XCTAssertTrue(item.waitForExistence(timeout: 20), identifier)
            item.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        func swipeBack() {
            let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.005, dy: 0.45))
            start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.45)))
        }
        func enterRejectedSession() {
            let value = "invalid-test-session"
            let field = ui.textInput(identifier: "wallet.provider.session", fallbackLabel: "Session token (optional)")
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            field.typeText(value)
            XCTAssertNotEqual(field.value as? String, value)
        }
        func pasteSession() {
            // XCTest records typeText arguments. Keep the disposable session out of diagnostics.
            let field = ui.textInput(identifier: "wallet.provider.session", fallbackLabel: "Session token (optional)")
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            let board = UIPasteboard.general
            board.setItems([["public.utf8-plain-text": provider.session]],
                           options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(30)])
            defer { board.items = [] }
            field.press(forDuration: 1)
            let paste = app.menuItems["Paste"].firstMatch
            XCTAssertTrue(paste.waitForExistence(timeout: 5))
            paste.tap()
            let allow = XCUIApplication(bundleIdentifier: "com.apple.springboard").buttons["Allow Paste"]
            if allow.waitForExistence(timeout: 2) { allow.tap() }
        }
        func capture(_ name: String) {
            let attachment = XCTAttachment(screenshot: app.screenshot())
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        func coldOffer() async throws {
            app.terminate()
            let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
            let link = try XCTUnwrap(URL(string: offer.offerUrl))
            guard #available(iOS 16.4, *) else { return XCTFail("Cold URL launch requires iOS 16.4.") }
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
        enterRejectedSession()
        ui.tapButton(identifier: "wallet.provider.continue", fallbackLabel: "Done")
        XCTAssertTrue(app.buttons["wallet.keySetupContinue"].waitForExistence(timeout: 10))
        capture("provider-selected")
        ui.completeKeySetupIfNeeded()
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")

        try await coldOffer()
        let rejection = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "Refresh the provider session")).firstMatch
        XCTAssertTrue(rejection.waitForExistence(timeout: 30))
        XCTAssertTrue(app.staticTexts["To replace a rejected session, open Settings → Wallet Provider."].waitForExistence(timeout: 10))
        capture("provider-rejected")

        reopen()
        XCTAssertTrue(app.descendants(matching: .any)["wallet.credentials.empty"].waitForExistence(timeout: 30))
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        select("wallet.settings.provider")
        XCTAssertTrue(app.buttons["wallet.provider.saveSession"].waitForExistence(timeout: 10))
        capture("provider-settings")
        pasteSession()
        ui.tapButton(identifier: "wallet.provider.saveSession", fallbackLabel: "Save session")
        XCTAssertTrue(app.descendants(matching: .any)
            .matching(NSPredicate(format: "label == %@", "Session settings updated.")).firstMatch.waitForExistence(timeout: 10))

        try await coldOffer()
        allowIdentityDocumentRegistrationIfRequested()
        waitForIdleResultDismissal(app, timeout: 90)
        let cards = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.credentialCard."))
        XCTAssertTrue(cards.firstMatch.waitForExistence(timeout: 30))
        let storedID = cards.firstMatch.identifier
        reopen()
        XCTAssertTrue(app.descendants(matching: .any)[storedID].waitForExistence(timeout: 30))
        capture("provider-stored")
    }
}
