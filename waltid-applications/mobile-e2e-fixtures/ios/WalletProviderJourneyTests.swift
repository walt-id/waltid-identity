#if canImport(TestHelpers)
import TestHelpers
#endif
import UIKit
import XCTest

/// Shared by both iOS demo UI test targets. Run against the coordinated Enterprise mobile fixture.
@MainActor
final class WalletProviderJourneyTests: XCTestCase {
    private func enterpriseFixture() throws -> EnterpriseMobileFixture {
        guard let address = ProcessInfo.processInfo.environment["ENTERPRISE_MOBILE_FIXTURE_BASE_URL"] else {
            throw XCTSkip("Requires the Enterprise mobile fixture")
        }
        return EnterpriseMobileFixture(baseURL: try XCTUnwrap(URL(string: address)))
    }

    private func providerSettings(baseURL: String, servicePath: String) -> [String: String] {
        let id = "provider-\(UUID().uuidString)"
        return [
            "WALLET_ID": id, "E2E_WALLET_ID": id,
            "WALLET_SIGNING_PROTECTION_MODE": "disabled",
            "WALLET_TEST_HTTP_ORIGIN": baseURL,
            "WALLET_PROVIDER_DISPLAY_NAME": "Demo Wallet Provider",
            "WALLET_PROVIDER_BASE_URL": baseURL,
            "WALLET_PROVIDER_SERVICE_PATH": servicePath,
        ]
    }

    private func select(_ identifier: String, in app: XCUIApplication) {
        let item = app.descendants(matching: .any).matching(identifier: identifier).firstMatch
        XCTAssertTrue(item.wait(for: \.isHittable, toEqual: true, timeout: 20), identifier)
        item.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
    }

    private func capture(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testLeavingCustomProviderSetupDiscardsTheSelection() async throws {
        let fixture = try enterpriseFixture()
        let provider = try await fixture.walletProvider(platform: .ios)
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        let sessionInput = app.descendants(matching: .any)["wallet.provider.session"]
        let settings = providerSettings(baseURL: provider.baseURL, servicePath: provider.servicePath)
        ui.launch(environment: settings, initializeSigningIdentity: false)
        select("wallet.keySetupEdit.Provider", in: app)
        select("wallet.provider.configured", in: app)
        select("wallet.provider.add", in: app)
        XCTAssertTrue(app.descendants(matching: .any)["wallet.provider.name"].waitForExistence(timeout: 10))
        capture(app, "provider-custom")
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.005, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.45)))
        XCTAssertTrue(sessionInput.waitForExistence(timeout: 10))
        capture(app, "provider-picker")
        ui.tapButton(identifier: "wallet.provider.back", fallbackLabel: "Back")
        select("wallet.keySetupEdit.Provider", in: app)
        XCTAssertTrue(app.descendants(matching: .any)["wallet.provider.none"].waitForExistence(timeout: 10))
        XCTAssertTrue(sessionInput.waitForNonExistence(timeout: 5))
    }

    func testColdOfferAndSessionReplacement() async throws {
        let fixture = try enterpriseFixture()
        let scenarios = try await fixture.scenarios()
        let scenario = try XCTUnwrap(scenarios.first { $0.id == "enterprise-mdl-wallet-provider" })
        let provider = try await fixture.walletProvider(platform: .ios)
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        let sessionInput = app.descendants(matching: .any)["wallet.provider.session"]
        let settings = providerSettings(baseURL: provider.baseURL, servicePath: provider.servicePath)

        func reopen() {
            app.terminate()
            ui.launch(environment: settings, initializeSigningIdentity: false)
            XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")
        }
        func enterRejectedSession() {
            let value = "invalid-test-session"
            XCTAssertTrue(sessionInput.waitForExistence(timeout: 10))
            sessionInput.tap()
            sessionInput.typeText(value)
            XCTAssertNotEqual(sessionInput.value as? String, value)
        }
        func pasteSession() {
            // XCTest records typeText arguments. Keep the disposable session out of diagnostics.
            XCTAssertTrue(sessionInput.wait(for: \.isHittable, toEqual: true, timeout: 10))
            let save = app.buttons["wallet.provider.saveSession"]
            XCTAssertFalse(save.isEnabled, "An empty replacement session must not be saved")
            let board = UIPasteboard.general
            board.setItems([["public.utf8-plain-text": provider.session]],
                           options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(120)])
            defer { board.items = [] }
            sessionInput.press(forDuration: 1)
            let paste = app.menuItems["Paste"].firstMatch
            XCTAssertTrue(paste.wait(for: \.isHittable, toEqual: true, timeout: 5))
            paste.tap()
            let allow = XCUIApplication(bundleIdentifier: "com.apple.springboard").buttons["Allow Paste"]
            // Permission can appear after the paste gesture, or already be granted.
            let handoff = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
                save.isEnabled || (allow.exists && allow.isHittable)
            }, object: nil)
            guard XCTWaiter.wait(for: [handoff], timeout: 10) == .completed else {
                return XCTFail("Neither the paste permission nor a valid replacement session appeared")
            }
            if !save.isEnabled { allow.tap() }
            // Keep the clipboard populated until the app has consumed and validated the paste.
            XCTAssertTrue(save.wait(for: \.isEnabled, toEqual: true, timeout: 10),
                          "The wallet did not accept the pasted session")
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
        select("wallet.keySetupEdit.Provider", in: app)
        select("wallet.provider.configured", in: app)
        enterRejectedSession()
        ui.tapButton(identifier: "wallet.provider.continue", fallbackLabel: "Done")
        XCTAssertTrue(app.buttons["wallet.keySetupContinue"].waitForExistence(timeout: 10))
        capture(app, "provider-selected")
        ui.completeKeySetupIfNeeded()
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")

        try await coldOffer()
        let rejection = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "Refresh the provider session")).firstMatch
        XCTAssertTrue(rejection.waitForExistence(timeout: 30))
        capture(app, "provider-rejected")

        reopen()
        XCTAssertTrue(app.descendants(matching: .any)["wallet.credentials.empty"].waitForExistence(timeout: 30))
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        select("wallet.settings.provider", in: app)
        XCTAssertTrue(app.buttons["wallet.provider.saveSession"].waitForExistence(timeout: 10))
        capture(app, "provider-settings")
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
        capture(app, "provider-stored")
    }
}
