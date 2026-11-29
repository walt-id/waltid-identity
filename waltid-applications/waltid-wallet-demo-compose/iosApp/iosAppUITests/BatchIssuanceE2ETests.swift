import XCTest

/// Runs against the coordinated Enterprise mobile fixture, using the real wallet and issuer.
@MainActor
final class BatchIssuanceE2ETests: XCTestCase {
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
        let environment = ["WALLET_ID": "batch-\(UUID().uuidString)", "ATTESTATION_BASE_URL": "", "TRANSACTION_DATA_PROFILES_URL": ""]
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
        for identifier in storedIDs.sorted() {
            let cardID = String(identifier.dropFirst("wallet.credentialCard.".count))
            let card = app.descendants(matching: .any)["history.card." + cardID].firstMatch
            func scrollTo(_ element: XCUIElement) {
                let viewport = app.frame.insetBy(dx: 0, dy: 72)
                for _ in 0..<8 {
                    if element.exists, element.isHittable, viewport.contains(element.frame) { return }
                    let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75))
                    let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35))
                    start.press(forDuration: 0.1, thenDragTo: end)
                }
                XCTAssertTrue(element.exists && element.isHittable, app.debugDescription)
            }
            scrollTo(card)
            card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            let current = app.descendants(matching: .any)["history.credential." + cardID].firstMatch
            XCTAssertTrue(current.waitForExistence(timeout: 10), app.debugDescription)
            let technical = app.descendants(matching: .any)["credential-technical-details"].firstMatch
            scrollTo(technical)
            technical.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            let technicalPage = app.staticTexts["history.technical." + cardID]
            XCTAssertTrue(technicalPage.waitForExistence(timeout: 10), app.debugDescription)
            let edge = app.coordinate(withNormalizedOffset: CGVector(dx: 0.03, dy: 0.5))
            edge.press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.5)))
            XCTAssertTrue(current.waitForExistence(timeout: 10), app.debugDescription)
            scrollTo(technical)
            app.descendants(matching: .any)["history.back"].firstMatch.tap()
            scrollTo(card)
        }
        app.descendants(matching: .any)["history.back"].firstMatch.tap()
        XCTAssertTrue(app.descendants(matching: .any)[original].firstMatch.waitForExistence(timeout: 10))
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
