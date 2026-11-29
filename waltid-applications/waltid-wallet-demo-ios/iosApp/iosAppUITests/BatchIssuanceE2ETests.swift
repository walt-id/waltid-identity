import XCTest
import TestHelpers

/// Runs against the coordinated Enterprise mobile fixture, using the real wallet and issuer.
@MainActor
final class BatchIssuanceE2ETests: XCTestCase {
    func testHistoryClockWithLargeTextAndNoCredentials() throws {
        let app = XCUIApplication()
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityM"]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_WALLET_ID": "empty-history-\(UUID().uuidString)",
                                "ATTESTATION_BASE_URL": "", "TRANSACTION_DATA_PROFILES_URL": ""])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")
        let cards = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.credentialCard."))
        XCTAssertEqual(cards.count, 0)
        let clock = app.buttons["wallet.transactionHistory"]
        let settings = app.buttons["wallet.settingsButton"]
        let nearby = app.buttons["wallet.proximityStartButton"]
        XCTAssertTrue(clock.isHittable && settings.isHittable && nearby.isHittable, app.debugDescription)
        XCTAssertEqual(clock.label, "Transaction history")
        XCTAssertLessThanOrEqual(nearby.frame.maxX, clock.frame.minX + 1)
        XCTAssertLessThanOrEqual(clock.frame.maxX, settings.frame.minX + 1)
        attachScreenshot(app, name: "Empty wallet Home at accessibility text size")
        clock.tap()
        XCTAssertTrue(app.descendants(matching: .any)["history.filter"].firstMatch.waitForExistence(timeout: 10))
    }

    func testExplicitCopiesSurviveRelaunch() async throws {
        continueAfterFailure = false
        guard let fixtureURL = ProcessInfo.processInfo.environment["ENTERPRISE_MOBILE_FIXTURE_BASE_URL"] else {
            throw XCTSkip("Start enterpriseMobileFixtureServer and supply ENTERPRISE_MOBILE_FIXTURE_BASE_URL")
        }
        let fixture = EnterpriseMobileFixture(baseURL: try XCTUnwrap(URL(string: fixtureURL)))
        let scenarios = try await fixture.scenarios()
        let scenario = try XCTUnwrap(scenarios.first { $0.id == "enterprise-mdl" })
        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        let environment = ["E2E_WALLET_ID": "batch-\(UUID().uuidString)", "ATTESTATION_BASE_URL": "", "TRANSACTION_DATA_PROFILES_URL": ""]
        ui.launch(environment: environment)
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")

        ui.openWalletLink(offer.offerUrl)
        XCTAssertTrue(ui.waitForOfferReview(timeout: 60), app.debugDescription)
        let increment = app.buttons["issuance-copies-org.iso.18013.5.1.mDL-Increment"]
        XCTAssertTrue(increment.waitForExistence(timeout: 10))
        XCTAssertEqual(increment.value as? String, "1", "Advertised batch support must not request extra copies")
        increment.tap()
        XCTAssertEqual(increment.value as? String, "2")
        attachScreenshot(app, name: "Two copies selected before acceptance")
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")

        allowIdentityDocumentRegistrationIfRequested()
        waitForIdleResultDismissal(app, timeout: 90)

        let cards = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.credentialCard."))
        let twoCards = NSPredicate { _, _ in Set(cards.allElementsBoundByIndex.map(\.identifier)).count == 2 }
        let stored = XCTNSPredicateExpectation(predicate: twoCards, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [stored], timeout: 90), .completed, app.debugDescription)
        let storedIDs = Set(cards.allElementsBoundByIndex.map(\.identifier))
        attachScreenshot(app, name: "Two credentials stored")

        app.terminate()
        ui.launch(
            environment: environment,
            initializeSigningIdentity: false
        )
        let walletReadyDeadline = Date().addingTimeInterval(60)
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")
        XCTAssertFalse(app.buttons["wallet.keySetupContinue"].exists, "Relaunch must reuse the saved signing identity")
        ui.returnToWallet()
        ui.assertExists(identifierPrefix: "wallet.credentialCard.", timeout: max(0, walletReadyDeadline.timeIntervalSinceNow))
        XCTAssertEqual(Set(cards.allElementsBoundByIndex.map(\.identifier)), storedIDs)
        attachScreenshot(app, name: "Same credentials after relaunch")

        ui.tapButton(identifier: "wallet.transactionHistory", fallbackLabel: "Transaction history")
        let filter = app.descendants(matching: .any)["history.filter"].firstMatch
        XCTAssertTrue(filter.waitForExistence(timeout: 10))
        filter.tap()
        let issuanceFilter = app.descendants(matching: .any).matching(
            NSPredicate(format: "identifier == %@ OR label == %@", "history.filter.CredentialIssuance", "CredentialIssuance")
        ).firstMatch
        XCTAssertTrue(issuanceFilter.waitForExistence(timeout: 10))
        issuanceFilter.tap()
        let event = app.descendants(matching: .any).matching(
            NSPredicate(format: "identifier BEGINSWITH %@", "history.row.")
        ).firstMatch
        XCTAssertTrue(event.waitForExistence(timeout: 10))
        let original = event.identifier
        event.tap()
        attachScreenshot(app, name: "Retained issuance detail")
        for identifier in storedIDs.sorted() {
            let cardID = String(identifier.dropFirst("wallet.credentialCard.".count))
            let card = app.descendants(matching: .any)["history.card." + cardID].firstMatch
            func scrollTo(_ element: XCUIElement) {
                for _ in 0..<8 where !element.isHittable { app.swipeUp() }
                XCTAssertTrue(element.isHittable, app.debugDescription)
            }
            scrollTo(card)
            card.tap()
            let technical = app.descendants(matching: .any)["credential-technical-details"].firstMatch
            scrollTo(technical)
            technical.tap()
            if identifier == storedIDs.sorted().first {
                XCTAssertTrue(app.navigationBars["Technical details"].waitForExistence(timeout: 10))
                app.terminate()
                ui.launch(environment: environment, initializeSigningIdentity: false, unlock: false)
                XCTAssertFalse(app.navigationBars["Technical details"].exists)
                ui.unlockWallet()
                XCTAssertTrue(app.navigationBars["Technical details"].waitForExistence(timeout: 30), app.debugDescription)
            }
            func popPage() {
                let edge = app.coordinate(withNormalizedOffset: CGVector(dx: 0.01, dy: 0.55))
                edge.press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.84, dy: 0.55)))
            }
            popPage()
            scrollTo(technical)
            popPage()
            scrollTo(card)
        }
        app.buttons["Close"].tap()
        XCTAssertTrue(app.descendants(matching: .any)[original].firstMatch.waitForExistence(timeout: 10))
        attachScreenshot(app, name: "Filtered transaction history")
        app.descendants(matching: .any)["history.close"].firstMatch.tap()
        XCTAssertTrue(app.buttons["wallet.transactionHistory"].waitForExistence(timeout: 10))
    }

    private func attachScreenshot(_ app: XCUIApplication, name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
