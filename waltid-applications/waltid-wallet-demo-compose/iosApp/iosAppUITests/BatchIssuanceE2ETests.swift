import XCTest

/// Runs against the coordinated Enterprise mobile fixture, using the real wallet and issuer.
@MainActor
final class BatchIssuanceE2ETests: XCTestCase {
    func testHistoryClockWithLargeTextAndNoCredentials() throws {
        let app = XCUIApplication()
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityM"]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["WALLET_ID": "empty-history-\(UUID().uuidString)",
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
        let base = try XCTUnwrap(URL(string: fixtureURL))
        let issuer = "http://\(try XCTUnwrap(base.host)):33334"
        let fixture = EnterpriseMobileFixture(baseURL: base)
        let scenarios = try await fixture.scenarios()
        let scenario = try XCTUnwrap(scenarios.first { $0.id == "enterprise-mdl" })
        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        let environment = ["WALLET_ID": "batch-\(UUID().uuidString)", "WALLET_TEST_HTTP_ORIGIN": issuer, "TRANSACTION_DATA_PROFILES_URL": ""]
        ui.launch(environment: environment)
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 60), "Wallet ready")

        ui.openDeepLink(offer.offerUrl)
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 60))
        let copies = app.staticTexts["issuance-copies-org.iso.18013.5.1.mDL"]
        XCTAssertTrue(copies.waitForExistence(timeout: 10))
        XCTAssertEqual(copies.label, "Copies: 1", "Advertised batch support must not request extra copies")
        app.swipeUp()
        ui.tapButton(identifier: "issuance-more-org.iso.18013.5.1.mDL", fallbackLabel: "More", useCoordinateTap: true)
        let updatedCopies = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == %@", "Copies: 2"), object: copies)
        XCTAssertEqual(XCTWaiter.wait(for: [updatedCopies], timeout: 10), .completed, app.debugDescription)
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
        ui.launchExpectingLoginAndUnlock(environment: environment)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: twoCards, object: nil)], timeout: 60), .completed)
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
        attachScreenshot(app, name: "Filtered transaction history")
        event.tap()
        XCTAssertTrue(app.descendants(matching: .any)["history.details"].firstMatch.waitForExistence(timeout: 10))
        attachScreenshot(app, name: "Retained issuance detail")
        func swipeBackInSheet() {
            // The moving sheet exports its layout frame before its bottom anchor is applied.
            // Start inside the visible surface, above the home indicator, in screen coordinates.
            let edge = app.coordinate(withNormalizedOffset: CGVector(dx: 0.015, dy: 0.85))
            edge.press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.85)))
        }
        for identifier in storedIDs.sorted() {
            let cardID = String(identifier.dropFirst("wallet.credentialCard.".count))
            let card = app.descendants(matching: .any)["history.card." + cardID].firstMatch
            func scrollTo(_ element: XCUIElement) {
                let viewport = app.frame.insetBy(dx: 0, dy: 72)
                for _ in 0..<8 {
                    if element.exists, element.isHittable, viewport.contains(element.frame) { return }
                    let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75))
                    let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35))
                    start.press(forDuration: 0.1, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.4)
                }
                XCTAssertTrue(element.exists && element.isHittable, app.debugDescription)
            }
            scrollTo(card)
            card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            let current = app.descendants(matching: .any)["history.credential." + cardID].firstMatch
            XCTAssertTrue(current.waitForExistence(timeout: 10), app.debugDescription)
            let claims = app.buttons["wallet.claimGroup.Credential_data"]
            if claims.exists && claims.value as? String == "Expanded" {
                scrollTo(claims)
                claims.tap()
                let collapsed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value == %@", "Collapsed"), object: claims)
                XCTAssertEqual(XCTWaiter.wait(for: [collapsed], timeout: 5), .completed, app.debugDescription)
            }
            let technical = app.descendants(matching: .any)["credential-technical-details"].firstMatch
            scrollTo(technical)
            technical.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            let technicalPage = app.staticTexts["history.technical." + cardID]
            XCTAssertTrue(technicalPage.waitForExistence(timeout: 10), app.debugDescription)
            if identifier == storedIDs.sorted().first {
                app.terminate()
                app.launch()
                XCTAssertTrue(ui.textInput(identifier: "wallet.pinInput", fallbackLabel: "PIN").waitForExistence(timeout: 10))
                XCTAssertFalse(technicalPage.exists)
                ui.unlockWallet()
                XCTAssertTrue(technicalPage.waitForExistence(timeout: 30), app.debugDescription)
            }
            swipeBackInSheet()
            XCTAssertTrue(current.waitForExistence(timeout: 10), app.debugDescription)
            swipeBackInSheet()
            XCTAssertTrue(app.descendants(matching: .any)["history.details"].firstMatch.waitForExistence(timeout: 10), app.debugDescription)
            XCTAssertTrue(card.waitForExistence(timeout: 10), app.debugDescription)
        }
        swipeBackInSheet()
        XCTAssertTrue(app.descendants(matching: .any)[original].firstMatch.waitForExistence(timeout: 10), app.debugDescription)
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
