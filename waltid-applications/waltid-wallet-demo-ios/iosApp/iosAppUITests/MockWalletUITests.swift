import CryptoKit
import XCTest
import notify

private extension XCTestCase {
    @MainActor func captureScreen(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}

@MainActor
final class MockWalletUITests: XCTestCase {
    func testReviewedAnnexCFailureRequiresANewRequest() throws {
        let app = try openReviewedAnnexCRequest(scenario: "failure")
        defer { app.terminate() }

        let share = app.buttons["wallet.presentationSubmitButton"]
        share.tap()
        app.alerts["Share with status issues?"].buttons["credential-status-confirm"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["The document could not be shared. Start a new request."].waitForExistence(timeout: 5))
        XCTAssertFalse(share.exists)
        XCTAssertFalse(app.buttons["Close"].exists)
        XCTAssertTrue(app.staticTexts["Response calls: 1"].exists)
        XCTAssertTrue(app.staticTexts["Delivered responses: 0"].exists)
    }

    func testReviewedAnnexCRequiresShareForThisRequest() throws {
        let app = try openReviewedAnnexCRequest()
        defer { app.terminate() }
        app.buttons["wallet.presentationSubmitButton"].tap()
        let alert = app.alerts["Share with status issues?"]
        XCTAssertTrue(alert.waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Response calls: 0"].exists)
        alert.buttons["credential-status-confirm"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["Delivered responses: 1"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Response calls: 1"].exists)
    }

    func testCancellingReviewedAnnexCReleasesNothing() throws {
        let app = try openReviewedAnnexCRequest()
        defer { app.terminate() }
        app.buttons["wallet.presentationCancelButton"].tap()
        XCTAssertTrue(app.staticTexts["Cancelled: yes"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Response calls: 0"].exists)
    }

    private func openReviewedAnnexCRequest(scenario: String = "direct") throws -> XCUIApplication {
        guard #available(iOS 26.0, *) else { throw XCTSkip("Identity document presentation requires iOS 26") }
        let app = XCUIApplication()
        WalletE2EUI(app: app).launch(environment: [
            "E2E_ANNEX_C_SCENARIO": scenario, "E2E_MOCK_WALLET": "1", "E2E_MOCK_STATUS": "revoked_current",
        ], unlock: false)
        XCTAssertTrue(app.staticTexts["Mobile Driving Licence"].waitForExistence(timeout: 10))
        assertVerifierSummaryContains("reader.example", in: app)
        XCTAssertTrue(app.staticTexts["Family name"].exists)
        XCTAssertTrue(app.staticTexts["Revoked"].exists)
        XCTAssertTrue(app.staticTexts["Response calls: 0"].exists)
        return app
    }

    func testStatusNotificationOpensCredentialAfterUnlockAndAcknowledgesIt() {
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_STATUS": "revoked_current",
            "E2E_MOCK_STATUS_NOTIFICATION": "1",
            "E2E_MOCK_STATUS_QUEUE": "1",
        ], unlock: false)

        let action = app.buttons["View credential"]
        let pin = ui.pinInput
        XCTAssertTrue(pin.waitForExistence(timeout: 10))
        XCTAssertFalse(action.exists)
        XCTAssertFalse(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Travel credential")).firstMatch.exists)

        ui.unlockWallet()
        XCTAssertTrue(action.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["1 more"].exists)
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label BEGINSWITH %@", "Checked: ")).firstMatch.exists)
        app.staticTexts["Travel credential - Revoked"].tap()
        XCTAssertTrue(action.exists)
        XCTAssertFalse(app.otherElements["wallet.credentialDetailsScreen"].exists)
        captureGallery(app, name: "native-ios-status-unlocked-notice")
        action.tap()
        ui.assertExists(identifier: "wallet.credentialDetailsScreen", timeout: 10)
        XCTAssertTrue(app.staticTexts["Travel credential"].exists)
        captureGallery(app, name: "native-ios-status-notice-details")
        ui.tapNavigationBack()
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Access credential - Revoked"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.staticTexts["1 more"].exists)
        XCTAssertFalse(app.staticTexts["Travel credential - Revoked"].exists)
        captureGallery(app, name: "native-ios-status-next-notice")
        app.buttons["Dismiss credential status notice"].tap()
        XCTAssertTrue(action.waitForNonExistence(timeout: 5))
    }

    func testClosingTheCredentialStatusNoticeStaysOnHome() {
        assertDismissingTheCredentialStatusNotice { $0.buttons["Dismiss credential status notice"].tap() }
    }

    func testSwipingTheCredentialStatusNoticeStaysOnHome() {
        assertDismissingTheCredentialStatusNotice { $0.staticTexts["Travel credential - Revoked"].swipeLeft() }
    }

    private func assertDismissingTheCredentialStatusNotice(_ dismiss: (XCUIApplication) -> Void) {
        let app = XCUIApplication()
        defer { app.terminate() }
        WalletE2EUI(app: app).launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_STATUS": "revoked_current",
            "E2E_MOCK_STATUS_NOTIFICATION": "1",
        ])

        let action = app.buttons["View credential"]
        XCTAssertTrue(action.waitForExistence(timeout: 10))
        dismiss(app)
        XCTAssertTrue(action.waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["wallet.scanButton"].exists)
    }

    func testCredentialStatusSettingsToggleAndBatchReport() async {
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        await runCredentialStatusSettingsReview(app, capturePrefix: "native-ios-mock")
    }

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
    }

    private static let didClientID = "decentralized_identifier:did:jwk:abc"

    func testStatusWarningInTheOnlineHostReturnsToReviewAndConfirms() {
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_STATUS": "revoked_current", "E2E_MOCK_PAYMENT": "none"])
        ui.openDeepLink("openid4vp://mock")
        let share = app.buttons["wallet.presentationSubmitButton"]
        XCTAssertTrue(share.waitForExistence(timeout: 10))
        XCTAssertEqual(share.label, "Share")
        XCTAssertTrue(app.staticTexts["Revoked"].exists)
        XCTAssertFalse(app.buttons["credential-status-confirm"].exists)
        share.tap()
        let alert = app.alerts["Share with status issues?"]
        XCTAssertTrue(alert.waitForExistence(timeout: 5))
        XCTAssertTrue(alert.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Mobile Driving Licence (Example Issuer): revoked")).firstMatch.exists)
        alert.buttons["credential-status-back"].firstMatch.tap()
        XCTAssertTrue(share.waitForExistence(timeout: 5))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationResult"].exists)
        share.tap()
        XCTAssertTrue(alert.waitForExistence(timeout: 5))
        XCTAssertEqual(alert.buttons["credential-status-confirm"].firstMatch.label, "Share anyway")
        alert.buttons["credential-status-confirm"].firstMatch.tap()
        XCTAssertEqual(ui.waitForStatus(prefixes: ["Presentation sent", "Present failed"], timeout: 10), "Presentation sent")
    }

    func testDuplicateExternalOfferKeepsItsSheetAndTransactionCode() throws {
        guard #available(iOS 16.4, *) else { throw XCTSkip("Opening a URL through XCTest requires iOS 16.4") }
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        app.launchEnvironment = ["E2E_WALLET_ID": "duplicate-\(UUID().uuidString)", "E2E_MOCK_WALLET": "1",
            "WALLET_SIGNING_PROTECTION_MODE": "disabled", "E2E_MOCK_TX_CODE_REQUIRED": "1"]
        app.open(URL(string: "openid-credential-offer://mock")!)
        ui.unlockWallet()
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 15))
        XCTAssertFalse(app.switches["issuance-select-ExampleCredential"].exists)
        XCTAssertFalse(app.buttons["wallet.offerAcceptButton"].isEnabled)
        let code = ui.txCodeInput
        let footer = app.otherElements["wallet.footer"]
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))
        for _ in 0..<4 where !code.isHittable || code.frame.maxY > footer.frame.minY { app.swipeUp() }
        XCTAssertLessThanOrEqual(code.frame.maxY, footer.frame.minY)
        captureScreen("transaction-code-keyboard-closed")
        print("Transaction code with keyboard closed: input \(code.frame), footer \(footer.frame)")
        code.tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5))
        code.typeText("123456")
        let visibleKeyboard = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            keyboard.frame.intersects(app.frame)
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [visibleKeyboard], timeout: 5), .completed)
        XCTAssertLessThanOrEqual(code.frame.maxY, footer.frame.minY)
        captureScreen("transaction-code-keyboard-open")
        print("Transaction code with keyboard open: input \(code.frame), footer \(footer.frame), keyboard \(keyboard.frame)")
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].isEnabled)
        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(app.buttons["wallet.external.close"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].isEnabled)
        let visibleCode = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            code.isHittable && code.frame.maxY <= footer.frame.minY
        }, object: nil)
        let settled = XCTWaiter.wait(for: [visibleCode], timeout: 5)
        XCTAssertEqual(settled, .completed,
            "After reopening: code \(code.frame), footer \(footer.frame), keyboard \(keyboard.frame)")
        XCTAssertTrue(keyboard.frame.intersects(app.frame))
        captureScreen("external-offer-sheet-with-transaction-code")
        print("Repeated transaction-code offer: input \(code.frame), footer \(footer.frame), keyboard visible \(keyboard.exists)")
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        waitForIdleResultDismissal(app)
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
    }

    func testExternalCallbackWithoutSessionExplainsRecoveryAfterUnlock() throws {
        guard #available(iOS 16.4, *) else { throw XCTSkip("Opening a URL through XCTest requires iOS 16.4") }
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        app.launchEnvironment = ["E2E_WALLET_ID": "external-callback-\(UUID().uuidString)", "E2E_MOCK_WALLET": "1",
            "WALLET_SIGNING_PROTECTION_MODE": "disabled"]
        app.open(URL(string: "openid://callback?code=orphan&state=lost")!)
        ui.unlockWallet()
        XCTAssertTrue(app.staticTexts["wallet.external.unavailable"].waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["wallet.external.retry"].exists)
        XCTAssertFalse(app.buttons["wallet.offerAcceptButton"].exists)
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close request")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
    }

    func testExternalOfferUnlocksIntoSheetAndWarmSharingKeepsItsReview() throws {
        guard #available(iOS 16.4, *) else { throw XCTSkip("Opening a URL through XCTest requires iOS 16.4") }
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        app.launchEnvironment = ["E2E_WALLET_ID": "external-\(UUID().uuidString)", "E2E_MOCK_WALLET": "1",
            "WALLET_SIGNING_PROTECTION_MODE": "disabled"]
        app.open(URL(string: "openid-credential-offer://mock")!)
        let pin = ui.pinInput
        XCTAssertTrue(pin.waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["wallet.scanButton"].exists)
        ui.replaceText(in: pin, value: "1234")
        ui.replaceText(in: ui.pinConfirmationInput, value: "1234")
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 15))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
        let information = app.buttons["issuance-details-ExampleCredential"]
        let informationReady = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            information.isHittable && information.frame.width >= 44 && information.frame.height >= 44
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [informationReady], timeout: 5), .completed,
            "The card information action must settle at a usable touch size after sheet presentation")
        XCTAssertEqual(information.label, "Credential information")
        XCTAssertFalse(app.staticTexts["issuance-identity-ExampleCredential"].exists)
        ui.tapButton(identifier: "issuance-details-ExampleCredential", fallbackLabel: "Credential information")
        XCTAssertTrue(app.staticTexts["Values have not been received yet."].waitForExistence(timeout: 5))
        ui.tapNavigationBack()
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["wallet.external.close"].exists)
        let offer = XCTAttachment(screenshot: app.screenshot())
        offer.name = "external-receive-sheet"; offer.lifetime = .keepAlways; add(offer)
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Receive")
        waitForIdleResultDismissal(app)
        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].waitForExistence(timeout: 15))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].waitForExistence(timeout: 5))
        let sharing = XCTAttachment(screenshot: app.screenshot())
        sharing.name = "external-share-sheet"; sharing.lifetime = .keepAlways; add(sharing)
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close request")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
    }

    func testUnsignedPaymentShowsLocalizedFieldsAndRequiresSeparateConfirmation() {
        continueAfterFailure = false
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "unsigned", "E2E_MOCK_STATUS": "revoked_current"])
        ui.openDeepLink("openid4vp://mock")
        ui.assertExists(identifier: "payment-unsigned-warning")
        XCTAssertTrue(app.staticTexts["Zahlung prüfen"].exists)
        XCTAssertTrue(app.staticTexts["11.56"].exists)
        XCTAssertTrue(app.staticTexts["EUR"].exists)
        XCTAssertTrue(app.staticTexts["Super Store"].exists)
        XCTAssertFalse(app.staticTexts["txn-1"].exists)
        XCTAssertFalse(app.staticTexts["bound-but-hidden"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["payment-security-hint"].exists)
        let toggle = app.buttons["payment-details-toggle"]
        revealReviewElement(toggle, in: app)
        toggle.tap()
        let transaction = app.staticTexts["txn-1"]
        XCTAssertTrue(transaction.waitForExistence(timeout: 5))
        revealReviewElement(transaction, in: app)
        XCTAssertTrue(app.staticTexts["Transaktions-ID"].exists)
        XCTAssertEqual(app.buttons["wallet.presentationSubmitButton"].label, "Zahlen")
        let details = XCTAttachment(screenshot: app.screenshot())
        details.name = "payment-localized-details"
        details.lifetime = .keepAlways
        add(details)
        ui.tapButton(identifier: "wallet.presentationSubmitButton", fallbackLabel: "Zahlen")
        let alert = app.alerts["Unsigned payment request"]
        XCTAssertTrue(alert.waitForExistence(timeout: 5))
        XCTAssertTrue(alert.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Mobile Driving Licence (Example Issuer): revoked")).firstMatch.waitForExistence(timeout: 5),
                      app.debugDescription)
        XCTAssertEqual(alert.buttons["payment-unsigned-confirm"].firstMatch.label, "Pay €11.56")
        let warning = XCTAttachment(screenshot: app.screenshot())
        warning.name = "payment-unsigned-confirmation"
        warning.lifetime = .keepAlways
        add(warning)
        alert.buttons["payment-unsigned-back"].firstMatch.tap()
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].exists)
        ui.tapButton(identifier: "wallet.presentationSubmitButton", fallbackLabel: "Zahlen")
        XCTAssertTrue(alert.waitForExistence(timeout: 5))
        alert.buttons["payment-unsigned-confirm"].firstMatch.tap()
        XCTAssertEqual(ui.waitForStatus(prefixes: ["Presentation sent", "Present failed"], timeout: 10), "Presentation sent")
    }

    func testPaymentActionsFitOneRowWithFullLabels() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "english"])
        ui.openDeepLink("openid4vp://mock")
        let confirm = app.buttons["wallet.presentationSubmitButton"]
        let cancel = app.buttons["wallet.presentationRejectButton"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        XCTAssertTrue(cancel.exists)
        XCTAssertEqual(confirm.label, "Confirm payment")
        XCTAssertEqual(cancel.label, "Cancel payment")
        XCTAssertEqual(cancel.frame.midY, confirm.frame.midY, accuracy: 1,
            "Normal-width payment actions must stay on one row")
        XCTAssertLessThanOrEqual(cancel.frame.maxX, confirm.frame.minX)
        for action in [cancel, confirm] {
            XCTAssertTrue(action.isHittable)
            XCTAssertGreaterThanOrEqual(action.frame.minX, app.frame.minX)
            XCTAssertLessThanOrEqual(action.frame.maxX, app.frame.maxX)
        }
        let capture = XCTAttachment(screenshot: app.screenshot())
        capture.name = "payment-actions-one-row"; capture.lifetime = .keepAlways; add(capture)
    }

    func testRecurringPaymentDetailsScrollAndCancelWithoutSubmitting() {
        recurringPaymentDetailsScrollAndCancel(largeText: false)
    }

    func testRecurringPaymentLargeTextScrollAndCancelWithoutSubmitting() {
        recurringPaymentDetailsScrollAndCancel(largeText: true)
    }

    private func recurringPaymentDetailsScrollAndCancel(largeText: Bool) {
        continueAfterFailure = false
        let app = XCUIApplication()
        if largeText { app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityM"] }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "recurring"])
        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(app.staticTexts["Super Store"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.images["payment-payee-logo"].exists, "An invalid logo must leave no placeholder")
        XCTAssertFalse(app.links["https://shop.example ↗"].exists)
        let cancel = app.buttons["wallet.presentationRejectButton"]
        let confirm = app.buttons["wallet.presentationSubmitButton"]
        let amount = app.staticTexts["11.56"].firstMatch
        let currency = app.staticTexts["EUR"].firstMatch
        XCTAssertFalse(app.staticTexts["Currency"].exists)
        XCTAssertFalse(app.staticTexts["Payee logo"].exists)
        revealReviewElement(amount, in: app)
        XCTAssertEqual(amount.frame.midY, currency.frame.midY, accuracy: 1,
            "Amount and currency stay on one line when they fit, including at large text sizes")
        XCTAssertLessThanOrEqual(amount.frame.maxX, currency.frame.minX)
        let payeeDetails = app.buttons["payment-payee-details-toggle"]
        revealReviewElement(payeeDetails, in: app)
        payeeDetails.tap()
        XCTAssertTrue(app.links["https://shop.example ↗"].waitForExistence(timeout: 5))
        if !largeText {
            app.links["https://shop.example ↗"].tap()
            XCTAssertTrue(XCUIApplication(bundleIdentifier: "com.apple.mobilesafari").wait(for: .runningForeground, timeout: 10))
            app.activate()
            XCTAssertTrue(app.links["https://shop.example ↗"].waitForExistence(timeout: 5), "Browser return keeps the expanded consent")
            XCTAssertFalse(app.staticTexts["Presentation sent"].exists)
        }
        if largeText { XCTAssertLessThan(cancel.frame.maxY, confirm.frame.minY) }
        else { XCTAssertEqual(cancel.frame.midY, confirm.frame.midY, accuracy: 1) }
        let details = app.buttons["payment-details-toggle"]
        revealReviewElement(details, in: app)
        XCTAssertTrue(app.staticTexts["Payment timing"].exists)
        XCTAssertTrue(app.staticTexts["Payment terms"].exists)
        XCTAssertFalse(app.staticTexts["Example Payments Ltd"].exists, "Supplementary fields start collapsed")
        XCTAssertTrue(app.staticTexts["9007199254740993.01"].exists)
        XCTAssertTrue(app.staticTexts["0.1234567890123456789"].exists)
        details.tap()
        XCTAssertEqual(details.value as? String, "Expanded")
        let transaction = app.staticTexts["recurring-ui-test"]
        revealReviewElement(transaction, in: app)
        let capture = XCTAttachment(screenshot: app.screenshot())
        capture.name = "recurring-payment-expanded-details"; capture.lifetime = .keepAlways; add(capture)
        XCTAssertTrue(transaction.isHittable, app.debugDescription)
        XCTAssertTrue(app.staticTexts["Example Payments Ltd"].exists)
        XCTAssertTrue(cancel.isHittable, "Actions remain available below scrolling terms")
        ui.tapButton(identifier: "wallet.presentationRejectButton", fallbackLabel: "Cancel payment")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.staticTexts["Presentation sent"].exists)
    }

    private func revealReviewElement(_ element: XCUIElement, in app: XCUIApplication) {
        let header = app.navigationBars["Share credentials"]
        let footer = app.otherElements["wallet.footer"]
        XCTAssertTrue(header.exists && footer.exists)
        func visible() -> Bool {
            guard element.isHittable else { return false }
            let frame = element.frame
            return frame.minY >= header.frame.maxY + 8 && frame.maxY <= footer.frame.minY - 8
        }
        // Hittability alone can include content underneath the fixed footer.
        for _ in 0..<20 {
            if visible() { return }
            let top = header.frame.maxY + 8
            let bottom = footer.frame.minY - 8
            let origin = app.coordinate(withNormalizedOffset: .zero)
            let start = origin.withOffset(CGVector(dx: app.frame.midX, dy: (top + bottom) / 2))
            let direction: CGFloat = element.frame.minY < top ? 1 : -1
            let end = start.withOffset(CGVector(dx: 0, dy: direction * (bottom - top) / 3))
            start.press(forDuration: 0.01, thenDragTo: end)
        }
        XCTAssertTrue(visible(), "Review control must be uncovered before interaction: \(element.identifier)")
    }

    func testMissingPaymentMetadataBlocksSharing() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "blocked"])
        ui.openDeepLink("openid4vp://mock")
        ui.assertExists(identifier: "payment-consent-blocked")
        XCTAssertFalse(app.buttons["wallet.presentationSubmitButton"].isEnabled)
        XCTAssertFalse(app.staticTexts["bound-but-hidden"].exists)
        XCTAssertFalse(app.alerts.firstMatch.exists)
    }

    func testPinKeyboardOpensOnColdLaunchWithoutInput() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchEnvironment = ["E2E_WALLET_ID": "pin-keyboard-\(UUID().uuidString)", "E2E_MOCK_WALLET": "1"]
        app.launch()
        let ui = WalletE2EUI(app: app)
        XCTAssertTrue(ui.pinInput.waitForExistence(timeout: 10))
        assertPinKeyboardAboveAction(app)
        let capture = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        capture.name = "pin-keyboard-on-cold-launch"; capture.lifetime = .keepAlways; add(capture)
    }

    func testPinCreationAndReplacementKeepKeyboardSafeUnlock() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        app.launchEnvironment = ["E2E_WALLET_ID": "pin-steps-\(UUID().uuidString)", "E2E_MOCK_WALLET": "1",
            "WALLET_SIGNING_PROTECTION_MODE": "disabled"]
        app.launch()
        let input = ui.pinInput
        XCTAssertTrue(input.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Step 1 of 2"].exists)
        XCTAssertFalse(app.secureTextFields["wallet.pinConfirmationInput"].exists)
        XCTAssertFalse(app.switches["wallet.pinBiometricToggle"].exists)
        assertPinKeyboardAboveAction(app)
        input.typeText("12")
        ui.tapButton(identifier: "wallet.pinClearButton", fallbackLabel: "Clear")
        XCTAssertEqual(input.value as? String, "")
        assertPinKeyboardAboveAction(app)
        // Exercise the visible keypad when comparing layout across the step transition.
        for digit in ["1", "2", "3"] { app.keyboards.firstMatch.keys[digit].tap() }
        XCTAssertTrue(app.staticTexts["Step 1 of 2"].exists)
        XCTAssertFalse(app.buttons["wallet.pinSubmitButton"].exists)
        let chooseY = input.frame.midY
        app.keyboards.firstMatch.keys["4"].tap()
        let confirmation = ui.pinConfirmationInput
        XCTAssertTrue(confirmation.waitForExistence(timeout: 5))
        XCTAssertFalse(input.exists)
        assertPinKeyboardAboveAction(app)
        XCTAssertEqual(confirmation.frame.midY, chooseY, accuracy: 2, "The retained editor must not jump between steps")
        confirmation.typeText("123")
        ui.tapButton(identifier: "wallet.pinBackButton", fallbackLabel: "Back")
        XCTAssertTrue(input.waitForExistence(timeout: 5))
        XCTAssertEqual(input.value as? String, "")
        assertPinKeyboardAboveAction(app)
        input.typeText("1234")
        XCTAssertTrue(confirmation.waitForExistence(timeout: 5))
        XCTAssertEqual(confirmation.value as? String, "")
        confirmation.typeText("4321")
        XCTAssertTrue(app.staticTexts["PIN confirmation does not match"].waitForExistence(timeout: 5))
        XCTAssertEqual(confirmation.value as? String, "")
        assertPinKeyboardAboveAction(app)
        let mismatch = XCTAttachment(screenshot: app.screenshot())
        mismatch.name = "pin-confirm-mismatch"; mismatch.lifetime = .keepAlways; add(mismatch)
        confirmation.typeText("1234")
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        ui.tapButton(identifier: "wallet.settingsLock", fallbackLabel: "Lock wallet")
        XCTAssertTrue(input.waitForExistence(timeout: 10))
        assertPinKeyboardAboveAction(app)
        input.typeText("0000")
        XCTAssertTrue(app.staticTexts["Wrong PIN"].waitForExistence(timeout: 5))
        XCTAssertEqual(input.value as? String, "")
        assertPinKeyboardAboveAction(app)
        input.typeText("12")
        let unlockKeyboard = XCTAttachment(screenshot: app.screenshot())
        unlockKeyboard.name = "pin-unlock-number-pad"; unlockKeyboard.lifetime = .keepAlways; add(unlockKeyboard)
        // Recover the editor and its partial PIN after a real loss of app/window focus.
        XCUIDevice.shared.press(.home)
        app.activate()
        XCTAssertTrue(input.waitForExistence(timeout: 10))
        input.tap()
        assertPinKeyboardAboveAction(app)
        XCTAssertEqual((input.value as? String)?.count, 2, "Refocusing must retain the partial PIN")
        input.typeText("34")
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(input.exists)
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10),
            "PIN verification must dismiss its keyboard before another flow starts: \(app.debugDescription)")

        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        app.buttons["wallet.settingsWalletAccess"].tap()
        ui.tapButton(identifier: "wallet.settingsChangePin", fallbackLabel: "Change PIN")
        let replacementInput = ui.pinInput
        XCTAssertTrue(replacementInput.waitForExistence(timeout: 5))
        assertPinKeyboardAboveAction(app)
        replacementInput.typeText("1234")
        XCTAssertTrue(app.staticTexts["Choose a new PIN"].waitForExistence(timeout: 5))
        XCTAssertEqual(replacementInput.value as? String, "")
        replacementInput.typeText("5678")
        let replacementConfirmation = ui.pinConfirmationInput
        XCTAssertTrue(replacementConfirmation.waitForExistence(timeout: 5))
        assertPinKeyboardAboveAction(app)
        replacementConfirmation.typeText("5678")
        XCTAssertTrue(app.staticTexts["PIN changed"].waitForExistence(timeout: 5))
        XCTAssertFalse(replacementConfirmation.exists)
        ui.tapNavigationBack()
        ui.tapButton(identifier: "wallet.settingsLock", fallbackLabel: "Lock wallet")
        XCTAssertTrue(replacementInput.waitForExistence(timeout: 5))
        replacementInput.typeText("1234")
        XCTAssertTrue(app.staticTexts["Wrong PIN"].waitForExistence(timeout: 5))
        XCTAssertEqual(replacementInput.value as? String, "")
        replacementInput.typeText("5678")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10))
    }

    private func assertPinKeyboardAboveAction(_ app: XCUIApplication) {
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.keys["1"].waitForExistence(timeout: 5), "PIN input must open the on-screen number pad, not just a keyboard accessory")
        for digit in 0...9 {
            XCTAssertTrue(keyboard.keys[String(digit)].isHittable, "PIN number key \(digit) must be visible and tappable")
        }
        XCTAssertFalse(app.buttons["wallet.pinKeyboardAction"].exists, "The four-digit PIN flow must not add a separate Done action")
        XCTAssertLessThanOrEqual(app.buttons["wallet.pinClearButton"].frame.maxY, keyboard.frame.minY,
            "The keyboard must not cover the PIN action")
    }

    func testScannerAndEmptyReviewsKeepActionsClearAndDiscardState() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        let status = app.descendants(matching: .any)["wallet.status"]
        XCTAssertFalse(status.exists, "An idle wallet must not show a generic readiness banner")
        XCTAssertFalse(app.tabBars.firstMatch.exists)
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["wallet.proximityStartButton"].isHittable)
        XCTAssertEqual(app.buttons["wallet.proximityStartButton"].label, "Share nearby")
        ui.tapButton(identifier: "wallet.scanButton", fallbackLabel: "Scan or paste a link")
        let cameraHeader = app.navigationBars["Scan QR code"]
        XCTAssertTrue(cameraHeader.waitForExistence(timeout: 5))
        let cameraY = cameraHeader.frame.minY
        ui.tapButton(identifier: "wallet.scanMode", fallbackLabel: "Enter a link")
        let input = ui.scanInput
        XCTAssertFalse(app.buttons["wallet.scanContinue"].isEnabled)
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
        XCTAssertLessThan(cameraY, app.frame.height / 5, "The scanner starts in the system's large sheet")
        XCTAssertEqual(app.navigationBars["Enter a link"].frame.minY, cameraY, accuracy: 2,
            "Switching input modes must not resize the scanner while its keyboard appears")
        // Direct typing preserves the scanner's automatic keyboard-focus contract.
        input.typeText("FIDO:/0123456789")
        XCTAssertEqual(input.value as? String, "FIDO:/0123456789")
        XCTAssertFalse(app.buttons["wallet.scanContinue"].isEnabled)
        input.typeKey("a", modifierFlags: .command)
        input.typeText(XCUIKeyboardKey.delete.rawValue)
        input.typeText("openid-credential-offer://mock")
        XCTAssertEqual(input.value as? String, "openid-credential-offer://mock")
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
        let action = app.buttons["wallet.scanContinue"]
        XCTAssertTrue(action.isEnabled)
        XCTAssertTrue(app.buttons["wallet.scanPaste"].exists && app.buttons["wallet.scanPaste"].isHittable)
        let capture = XCTAttachment(screenshot: app.screenshot())
        capture.name = "scanner-keyboard-action-clearance"; capture.lifetime = .keepAlways; add(capture)
        XCTAssertLessThanOrEqual(action.frame.maxY, app.keyboards.firstMatch.frame.minY)
        action.tap()
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        ui.assertExists(identifier: "wallet.offerAcceptButton")
        ui.assertExists(identifier: "wallet.offerCredentialsSection")
        XCTAssertFalse(app.descendants(matching: .any)["wallet.status.feedback"].exists)
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].isHittable)
        XCTAssertLessThanOrEqual(app.buttons["wallet.offerAcceptButton"].frame.maxY, app.frame.maxY)
        let offer = XCTAttachment(screenshot: app.screenshot())
        offer.name = "receive-review-actions"; offer.lifetime = .keepAlways; add(offer)
        XCTAssertFalse(input.exists)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
        let compactReview = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            app.navigationBars["Receive credentials"].frame.minY > app.frame.height / 5
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [compactReview], timeout: 5), .completed,
            "Replacing the scanner with a short review must retain content-based sheet sizing")
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close request")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["No credentials yet"].exists)
        XCTAssertTrue(app.buttons["wallet.proximityStartButton"].isHittable)
        ui.openScanner()
        XCTAssertFalse(app.buttons["wallet.scanContinue"].isEnabled)
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
        ui.returnToWallet()
        XCTAssertTrue(app.buttons["wallet.scanButton"].isHittable)
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 5),
            "Closing the scanner must dismiss its keyboard before continuing on Home")
        XCTAssertTrue(app.buttons["wallet.proximityStartButton"].isHittable)

        ui.openWalletLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
        ui.assertExists(identifier: "wallet.presentTabContent")
        XCTAssertTrue(app.buttons["wallet.presentationRejectButton"].isEnabled)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.status.feedback"].exists)
        XCTAssertTrue(app.buttons["wallet.presentationRejectButton"].isHittable)
        XCTAssertLessThanOrEqual(app.buttons["wallet.presentationRejectButton"].frame.maxY, app.frame.maxY)
        let share = XCTAttachment(screenshot: app.screenshot())
        share.name = "share-review-actions"; share.lifetime = .keepAlways; add(share)
    }

    func testWalletReadinessOutlivesTheSuccessBannerAcrossRestart() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        for _ in 0..<2 {
            ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
            XCTAssertTrue(app.descendants(matching: .any)["wallet.credentials.empty"].waitForExistence(timeout: 20))
            let hidden = XCTNSPredicateExpectation(
                predicate: NSPredicate(format: "exists == false"),
                object: app.descendants(matching: .any)["wallet.status"]
            )
            XCTAssertEqual(XCTWaiter.wait(for: [hidden], timeout: 10), .completed)
            XCTAssertEqual(ui.waitUntilWalletReady(timeout: 2), "Wallet ready")
            app.terminate()
        }
    }

    func testCredentialsStayLoadingUntilTheInitialReadCompletes() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_HOLD_INITIAL_READ": "1"])
        let completeRead = app.buttons["wallet.test.completeInitialRead"]
        XCTAssertTrue(completeRead.waitForExistence(timeout: 3), "The initial mock read must be pending")
        let loading = app.descendants(matching: .any)["wallet.credentials.loading"].firstMatch
        XCTAssertTrue(loading.waitForExistence(timeout: 3))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentials.empty"].exists)
        XCTAssertNil(ui.waitUntilWalletReady(timeout: 1), "Wallet readiness must include the initial credential read")
        completeRead.tap()
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 20), "Wallet ready")
        XCTAssertTrue(app.descendants(matching: .any)["wallet.credentials.empty"].waitForExistence(timeout: 3))
        XCTAssertFalse(loading.exists)
    }

    func testSettingsResetNavigationExternalOfferAndLock() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )
        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertFalse(app.buttons["wallet.settingsButton"].isHittable)
        ui.returnToWallet()
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        XCTAssertFalse(app.buttons["wallet.flowBack"].isHittable)
        XCTAssertFalse(app.buttons["wallet.scanButton"].isHittable)
        let root = XCTAttachment(screenshot: app.screenshot())
        root.name = "settings-root"
        root.lifetime = .keepAlways
        add(root)
        ui.assertExists(identifier: "wallet.settingsProximityPresentation")
        ui.tapElement(identifier: "wallet.settingsProximityPresentation")
        app.buttons["wallet.settingsConnectionMethod"].tap()
        ui.assertExists(identifier: "wallet.settingsProximityDefault")
        ui.assertExists(identifier: "wallet.settingsProximityNfcV2Hybrid")
        ui.assertExists(identifier: "wallet.settingsProximityNfcV2Direct")

        ui.tapElement(identifier: "wallet.settingsProximityNfcV2Direct")
        XCTAssertEqual(
            app.buttons["wallet.settingsProximityNfcV2Direct"].value as? String,
            "Selected"
        )

        ui.tapElement(identifier: "wallet.settingsProximityDefault")
        XCTAssertEqual(
            app.buttons["wallet.settingsProximityDefault"].value as? String,
            "Selected"
        )
        ui.tapNavigationBack()
        ui.assertExists(identifier: "wallet.settingsReaderAuthentication")
        ui.tapElement(identifier: "wallet.settingsReaderAuthentication")

        let allowUntrusted = app.descendants(matching: .any)[
            "wallet.settingsReaderPolicyAllowUntrusted"
        ]
        let requireTrusted = app.descendants(matching: .any)[
            "wallet.settingsReaderPolicyRequireTrusted"
        ]
        XCTAssertTrue(allowUntrusted.waitForExistence(timeout: 10))
        XCTAssertTrue(requireTrusted.waitForExistence(timeout: 10))
        XCTAssertTrue(
            app.buttons["wallet.settingsReaderTrustImport"].waitForExistence(timeout: 10)
        )

        allowUntrusted.tap()
        XCTAssertTrue(allowUntrusted.isSelected)
        XCTAssertEqual(allowUntrusted.value as? String, "Selected")
        requireTrusted.tap()
        XCTAssertTrue(requireTrusted.isSelected)
        XCTAssertEqual(requireTrusted.value as? String, "Selected")
        XCTAssertEqual(allowUntrusted.value as? String, "Not selected")

        // List creates off-screen rows lazily; the strict-policy warning can push Reset below the viewport.
        ui.assertExists(identifier: "wallet.settingsReaderTrustReset")
        ui.tapButton(
            identifier: "wallet.settingsReaderTrustReset",
            fallbackLabel: "Reset reader trust"
        )
        let resetConfirmation = app.buttons["wallet.readerTrustResetConfirm"].firstMatch
        let resetReady = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "exists == true AND hittable == true"),
            object: resetConfirmation
        )
        XCTAssertEqual(XCTWaiter.wait(for: [resetReady], timeout: 10), .completed)
        resetConfirmation.tap()
        for _ in 0..<4 where !allowUntrusted.isHittable { app.swipeDown() }
        let resetApplied = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "value == %@", "Selected"),
            object: allowUntrusted
        )
        XCTAssertEqual(XCTWaiter.wait(for: [resetApplied], timeout: 10), .completed)
        XCTAssertEqual(allowUntrusted.value as? String, "Selected")
        XCTAssertFalse(app.buttons["wallet.settingsReaderTrustReset"].exists)
        XCTAssertFalse(app.buttons["wallet.settingsBack"].exists)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(app.buttons["wallet.settingsConnectionMethod"].waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()
        ui.tapElement(identifier: "wallet.settingsBack")
        ui.assertExists(identifier: "wallet.scanButton")

        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        XCTAssertTrue(app.buttons["wallet.settingsBack"].waitForExistence(timeout: 5))
        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 15))
        XCTAssertFalse(app.buttons["wallet.settingsBack"].exists)
        XCTAssertEqual(app.navigationBars.matching(identifier: "Receive credentials").count, 1)
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close request")
        let home = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == true"),
            object: app.buttons["wallet.scanButton"])
        XCTAssertEqual(XCTWaiter.wait(for: [home], timeout: 5), .completed)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)

        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        ui.tapButton(identifier: "wallet.settingsLock", fallbackLabel: "Lock wallet")
        XCTAssertTrue(app.secureTextFields["wallet.pinInput"].waitForExistence(timeout: 10))
    }

    func testProximityPresentationCanBeDismissedAndStartedAgain() throws {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        let proximityScreen = app.descendants(matching: .any)["wallet.proximityScreen"]
        func captureNearby(_ name: String) {
            let capture = XCTAttachment(screenshot: app.screenshot())
            capture.name = name; capture.lifetime = .keepAlways; add(capture)
        }
        func settledTop(of header: XCUIElement, matching position: @escaping (CGFloat) -> Bool) -> CGFloat? {
            var previous: CGFloat?
            let settled = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
                guard let frame = try? header.snapshot().frame, !frame.isEmpty, !frame.isInfinite,
                      position(frame.minY) else {
                    previous = nil
                    return false
                }
                defer { previous = frame.minY }
                return previous.map { abs($0 - frame.minY) <= 2 } ?? false
            }, object: nil)
            return XCTWaiter.wait(for: [settled], timeout: 10) == .completed ? previous : nil
        }
        for attempt in 0..<2 {
            ui.tapButton(identifier: "wallet.proximityStartButton", fallbackLabel: "Present to nearby reader")
            XCTAssertTrue(proximityScreen.waitForExistence(timeout: 10))
            XCTAssertFalse(app.buttons["wallet.settingsButton"].isHittable)
            let header = app.navigationBars["Share nearby"]
            let compactThreshold = app.frame.height / 5
            let compactTop = try XCTUnwrap(settledTop(of: header) { $0 > compactThreshold },
                "Nearby choices must settle in their compact position")
            if attempt == 0 { captureNearby("Nearby compact choices") }
            ui.tapButton(identifier: "proximity-connection-options", fallbackLabel: "Connection options")
            let optionsHeader = app.navigationBars["Connection method"]
            XCTAssertTrue(optionsHeader.waitForExistence(timeout: 5))
            _ = try XCTUnwrap(settledTop(of: optionsHeader) { $0 < compactTop - 40 },
                "Connection options must expand from the compact position")
            if attempt == 0 { captureNearby("Nearby connection options") }
            optionsHeader.buttons.firstMatch.tap()
            XCTAssertTrue(header.waitForExistence(timeout: 5))
            _ = try XCTUnwrap(settledTop(of: header) { abs($0 - compactTop) <= 2 },
                "Nearby choices must return to their compact position")
            if attempt == 0 { captureNearby("Nearby options return") }
            ui.tapButton(identifier: "wallet.flowBack", fallbackLabel: "Close nearby sharing")

            let dismissed = XCTNSPredicateExpectation(
                predicate: NSPredicate(format: "exists == false"),
                object: proximityScreen
            )
            XCTAssertEqual(XCTWaiter.wait(for: [dismissed], timeout: 10), .completed)
            XCTAssertTrue(app.buttons["wallet.scanButton"].isHittable)
            XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        }
    }

    func testDeepLinksReceiveAndRepeatedPresentationRetainsDisclosures() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")

        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
        XCTAssertTrue(app.staticTexts["Example Issuer"].waitForExistence(timeout: 10))
        ui.assertExists(identifier: "wallet.offerCredentialsSection")
        XCTAssertTrue(app.staticTexts["Example"].waitForExistence(timeout: 10))
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Receive")
        waitForIdleResultDismissal(app)
        ui.assertExists(identifierPrefix: "wallet.credentialCard.")

        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 10))
        let presentationURL = "openid4vp://mock"
        ui.openDeepLink(presentationURL)
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isEnabled)
        XCTAssertTrue(app.staticTexts["Information to share"].waitForExistence(timeout: 5))
        ui.openDeepLink(presentationURL)
        XCTAssertTrue(app.staticTexts["Information to share"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
    }

    func testTransactionCodeOfferCanBeDeclinedWithoutCode() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_TX_CODE_REQUIRED": "1",
            "E2E_MOCK_WALLET_DELAY_MS": "150",
        ])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.secureTextFields["wallet.txCodeInput"].waitForExistence(timeout: 10))
        let transactionCodeSection = app.staticTexts["wallet.offerTransactionCodeSection"]
        XCTAssertTrue(transactionCodeSection.waitForExistence(timeout: 10))
        let accept = app.buttons["Accept"]
        let decline = app.buttons["Decline"]
        XCTAssertTrue(accept.waitForExistence(timeout: 10))
        XCTAssertFalse(accept.isEnabled)
        XCTAssertTrue(decline.waitForExistence(timeout: 10))
        XCTAssertTrue(decline.isEnabled)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.status.feedback"].exists,
            "A transaction-code prompt must not restore a routine readiness banner")
        XCTAssertLessThan(transactionCodeSection.frame.maxY, decline.frame.minY,
            "The transaction-code prompt must clear the decline action")
        let review = XCTAttachment(screenshot: app.screenshot())
        review.name = "transaction-code-review-actions"; review.lifetime = .keepAlways; add(review)
        decline.tap()

        waitForIdleResultDismissal(app)
        ui.assertExists(identifier: "wallet.credentials.empty")
        XCTAssertFalse(app.buttons["wallet.offerAcceptButton"].exists)
        XCTAssertFalse(app.secureTextFields["wallet.txCodeInput"].exists)
        XCTAssertFalse(app.buttons["wallet.receiveNewButton"].exists)
    }

    func testPresentationDeclineSendsProtocolRejection() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])

        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")

        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)

        assertVerifierSummaryContains("Example Verifier", in: app)
        assertVerifierSummaryContains("Warning", in: app)
        XCTAssertFalse(app.staticTexts["No message-level encryption"].exists)
        XCTAssertFalse(app.buttons["review-sign-in-identifier"].exists)
        captureScreen("consent-encrypted")
        ui.tapButton(identifier: "wallet.presentationRejectButton", fallbackLabel: "Decline payment")
        XCTAssertEqual(
            ui.waitForStatus(prefixes: ["Presentation rejected", "Reject failed"], timeout: 10),
            "Presentation rejected"
        )
        XCTAssertFalse(app.buttons["wallet.presentationRejectButton"].exists)
        XCTAssertFalse(app.buttons["wallet.presentationNewButton"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        waitForIdleResultDismissal(app)
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
    }

    func testOfferShowsCredentialWithoutUnissuedClaims() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_MDOC_METADATA": "1",
        ])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)

        ui.assertExists(identifier: "wallet.offerCredentialsSection")
        XCTAssertTrue(app.staticTexts["Example"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["wallet.offerSupportedClaims"].exists)
        XCTAssertFalse(app.staticTexts["mso_mdoc"].exists)
        XCTAssertFalse(app.staticTexts["18 or older"].exists)
    }

    func testSigningRetryKeepsTheOfferedCredentialAndItsInformation() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_SIGNING_DISMISSED": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10))
        ui.assertExists(identifier: "issuance-large-art-ExampleCredential", timeout: 5)

        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        XCTAssertTrue(app.buttons["Approve signing"].waitForExistence(timeout: 10))
        ui.assertExists(identifier: "issuance-large-art-ExampleCredential", timeout: 5)
        XCTAssertEqual(app.staticTexts["issuance-copies-ExampleCredential"].label, "Records: 2 · Copies per record: 1")
        ui.tapButton(identifier: "issuance-details-ExampleCredential", fallbackLabel: "Credential information")
        XCTAssertTrue(app.staticTexts["Values have not been received yet."].waitForExistence(timeout: 5))
    }

    func testRequestCanBeReviewedAndDeclinedWithoutStoredCredentials() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_NO_MATCHES": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.buttons["wallet.presentationRejectButton"].isEnabled)
        XCTAssertFalse(app.buttons["wallet.presentationSubmitButton"].isEnabled)
        ui.tapButton(identifier: "wallet.presentationRejectButton", fallbackLabel: "Decline")
        XCTAssertEqual(ui.waitForStatus(prefixes: ["Presentation rejected", "Reject failed"], timeout: 10), "Presentation rejected")
    }

    private func openRightToLeftCredentialInformation(in app: XCUIApplication) -> WalletE2EUI {
        app.launchArguments += ["-AppleTextDirection", "YES", "-NSForceRightToLeftWritingDirection", "YES"]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid-credential-offer://mock")
        ui.tapButton(identifier: "issuance-details-ExampleCredential", fallbackLabel: "Credential information")
        XCTAssertTrue(app.staticTexts["Values have not been received yet."].waitForExistence(timeout: 5))
        return ui
    }

    func testDuplicateExternalOfferPreservesCredentialInformation() {
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = openRightToLeftCredentialInformation(in: app)
        ui.openDeepLink("openid-credential-offer://mock")
        XCTAssertTrue(app.staticTexts["Values have not been received yet."].waitForExistence(timeout: 5))
        // A second details page would show the same text but require a second Back.
        let details = app.navigationBars["Credential information"]
        let back = details.buttons.firstMatch
        XCTAssertTrue(back.wait(for: \.isHittable, toEqual: true, timeout: 5))
        back.tap()
        XCTAssertTrue(details.waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].wait(for: \.isHittable, toEqual: true, timeout: 5))
    }

    func testRightToLeftSwipeReturnsFromCredentialInformationToExternalOffer() {
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = openRightToLeftCredentialInformation(in: app)
        let navigationBar = app.navigationBars["Credential information"]
        let back = navigationBar.buttons.firstMatch
        XCTAssertTrue(back.wait(for: \.isHittable, toEqual: true, timeout: 5))
        XCTAssertGreaterThan(back.frame.midX, app.frame.midX, "Native Back must follow the RTL leading edge")
        let details = XCTAttachment(screenshot: app.screenshot())
        details.name = "rtl-credential-information"
        details.lifetime = .keepAlways
        add(details)
        // Exercise the RTL leading-edge navigation gesture across the bar.
        navigationBar.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 0.5))
            .withOffset(CGVector(dx: -3, dy: 0))
            .press(forDuration: 0.05, thenDragTo: navigationBar.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0.5))
                .withOffset(CGVector(dx: 3, dy: 0)), withVelocity: .slow, thenHoldForDuration: 0.2)
        XCTAssertTrue(navigationBar.waitForNonExistence(timeout: 5),
                      "Swiping back must pop the detail page without closing the offer")
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].wait(for: \.isHittable, toEqual: true, timeout: 5))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close request")
        XCTAssertTrue(app.buttons["wallet.scanButton"].wait(for: \.isHittable, toEqual: true, timeout: 5))
    }

    func testRevokedWalletUnitShowsProviderRecoveryAndDone() {
        let app = XCUIApplication()
        defer { app.terminate() }
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_REVOKE_WALLET_UNIT_AFTER_ISSUANCE": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        receiveMockCredential(app: app, ui: ui)
        ui.tapButton(identifier: "issuance-done", fallbackLabel: "Done")

        ui.openWalletLink("openid-credential-offer://mock-fresh")
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        let done = app.buttons["issuance-done"]
        XCTAssertTrue(done.waitForExistence(timeout: 5))
        XCTAssertEqual(done.label, "Done")
        let recovery = "This wallet can’t receive Example. Your wallet provider has deactivated this wallet on this device. " +
            "Contact your wallet provider for help setting it up again."
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", recovery)).firstMatch.waitForExistence(timeout: 5))
        XCTAssertFalse(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Contact the issuer about a new offer")).firstMatch.exists)
        XCTAssertFalse(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "private provider diagnostic")).firstMatch.exists)
        XCTAssertFalse(app.buttons["wallet.offerAcceptButton"].exists)
        captureScreen("receiving-revoked-result")
        done.tap()
        XCTAssertTrue(app.buttons["wallet.credentialCard.cred-1"].waitForExistence(timeout: 5))
    }

    func testOpenReceiptDetailReloadsWhenRefreshReplacesTheSameCredential() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        let signal = "id.walt.walletdemo.test.refresh.\(UUID().uuidString)"
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_RECEIPT_REFRESH_SIGNAL": signal])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        receiveMockCredential(app: app, ui: ui)
        ui.tapButton(identifier: "issuance-refresh", fallbackLabel: "Refresh status")
        ui.tapElement(identifierPrefix: "issuance-saved-")
        XCTAssertTrue(app.staticTexts["Ada"].waitForExistence(timeout: 5))

        XCTAssertEqual(notify_post(signal), UInt32(NOTIFY_STATUS_OK))
        XCTAssertTrue(app.staticTexts["Grace"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.staticTexts["Ada"].exists)
        XCTAssertTrue(app.navigationBars["Credential information"].exists)
    }

    func testReceivedAndStoredCredentialDetailsRetainSuccessAndImages() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        receiveMockCredential(app: app, ui: ui)
        ui.tapElement(identifierPrefix: "issuance-saved-", in: app.otherElements["issuance-receipt-ready"])
        XCTAssertTrue(app.navigationBars["Credential information"].waitForExistence(timeout: 5))
        ui.tapNavigationBack()
        XCTAssertTrue(app.buttons["issuance-done"].waitForExistence(timeout: 5))
        let unwantedDismissal = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"),
            object: app.buttons["issuance-done"])
        unwantedDismissal.isInverted = true
        XCTAssertEqual(XCTWaiter.wait(for: [unwantedDismissal], timeout: 6), .completed)
        ui.tapButton(identifier: "issuance-done", fallbackLabel: "Done")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))
        let card = app.buttons["wallet.credentialCard.cred-1"]
        XCTAssertTrue(card.waitForExistence(timeout: 10))
        XCTAssertTrue(card.isHittable)
        card.tap()
        ui.assertExists(identifier: "wallet.credentialDetailsScreen", timeout: 10)
        ui.assertExists(identifier: "wallet.claim.given_name")
        ui.assertClaimImage("portrait")
        ui.assertClaimImage("signature_usual_mark")
        ui.assertClaimImage("verification_artifact").tap()
        ui.assertExists(identifierPrefix: "wallet.claimImageViewer.", timeout: 10)
        XCTAssertTrue(app.images["Full-screen credential image"].waitForExistence(timeout: 10))
        ui.tapElement(identifierPrefix: "wallet.claimImageViewerClose.")
        XCTAssertFalse(app.images["Full-screen credential image"].waitForExistence(timeout: 1))
        ui.assertExists(identifier: "wallet.credentialDetailsScreen", timeout: 10)
        ui.assertClaimImage("verification_artifact")
        ui.tapButton(identifier: "credential-technical-details", fallbackLabel: "Technical details")
        XCTAssertTrue(app.navigationBars["Technical details"].waitForExistence(timeout: 5))
        XCTAssertEqual(app.navigationBars.allElementsBoundByIndex.filter(\.isHittable).count, 1)
        ui.assertExists(identifier: "wallet.claim.system_format")
        let technical = XCTAttachment(screenshot: app.screenshot())
        technical.name = "stored-credential-technical-one-header"; technical.lifetime = .keepAlways; add(technical)
        ui.tapNavigationBack()
        ui.assertExists(identifier: "wallet.credentialDetailsScreen")
        // Back retains the parent scroll position. Return to the claim near the top.
        for _ in 0..<4 where !app.staticTexts["wallet.claim.given_name"].exists { app.swipeDown() }
        ui.assertExists(identifier: "wallet.claim.given_name")
        ui.openScanner()
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)
        ui.returnToWallet()
        ui.tapElement(identifierPrefix: "wallet.credentialCard.")
        ui.assertExists(identifier: "wallet.claim.given_name")
        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.claim.given_name"].exists)
        ui.returnToWallet()
        ui.tapElement(identifierPrefix: "wallet.credentialCard.")
        ui.assertExists(identifier: "wallet.claim.given_name")
    }

    func testReceiveAndPresentKeepPreparationInTheCurrentJourney() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_HOLD_JOURNEY": "1",
        ])

        func completeStep() {
            let button = app.buttons["wallet.test.completeJourneyStep"]
            XCTAssertTrue(button.waitForExistence(timeout: 10))
            button.tap()
        }

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertEqual(
            ui.waitForStatus(prefixes: ["Resolving credential offer", "Receive failed"], timeout: 10),
            "Resolving credential offer..."
        )
        XCTAssertFalse(app.descendants(matching: .any)["wallet.offerInput"].exists)
        XCTAssertFalse(app.buttons["wallet.receiveButton"].exists)
        completeStep()
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        XCTAssertEqual(
            ui.waitForStatus(prefixes: ["Receiving credential", "Receive failed"], timeout: 10),
            "Receiving credential..."
        )
        XCTAssertFalse(app.buttons["wallet.offerAcceptButton"].isEnabled)
        completeStep()
        XCTAssertTrue(app.staticTexts["Saved · 1"].waitForExistence(timeout: 10), app.debugDescription)

        ui.openWalletLink("openid4vp://mock")
        XCTAssertEqual(
            ui.waitForStatus(prefixes: ["Resolving presentation", "Preview failed"], timeout: 10),
            "Resolving presentation..."
        )
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        XCTAssertFalse(app.buttons["wallet.presentButton"].exists)
        completeStep()
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
    }

    func testScanReceiveDetailsAndShareUsesMockWallet() {
        let app = XCUIApplication()
        app.launchArguments += ["-AppleLanguages", "(en)", "-AppleLocale", "en_GB"]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "TZ": "UTC"])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.returnToWallet()
        XCTAssertTrue(app.staticTexts["No credentials yet"].waitForExistence(timeout: 10))

        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        ui.tapButton(identifier: "issuance-details-ExampleCredential", fallbackLabel: "Credential information")
        XCTAssertTrue(app.staticTexts["Values have not been received yet."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["The issuer has not supplied claim definitions."].exists)
        ui.tapNavigationBack()
        XCTAssertTrue(app.buttons["wallet.offerAcceptButton"].isEnabled)
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        XCTAssertTrue(app.staticTexts["Saved · 1"].waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(app.tabBars.firstMatch.exists)
        XCTAssertFalse(app.buttons["wallet.receiveNewButton"].exists)
        // Observe the untouched success returning Home; do not close it through a helper.
        waitForIdleResultDismissal(app)
        ui.assertExists(identifierPrefix: "wallet.credentialCard.")
        XCTAssertTrue(app.staticTexts["Mobile Driving Licence"].waitForExistence(timeout: 10))
        let credentialCard = app.buttons["wallet.credentialCard.cred-1"]
        XCTAssertTrue(credentialCard.waitForExistence(timeout: 10), "Mock credential card was not shown")
        ui.tapElement(identifierPrefix: "wallet.credentialCard.")
        XCTAssertTrue(app.descendants(matching: .any)["wallet.credentialOverview.cred-1"].waitForExistence(timeout: 10))
        let personal = app.buttons["wallet.claimGroupDisclosure.Personal_details"]
        XCTAssertTrue(personal.waitForExistence(timeout: 10))
        XCTAssertEqual(personal.value as? String, "Expanded")
        ui.assertClaimImage("portrait")
        XCTAssertTrue(app.staticTexts["Mobile Driving Licence"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Issuer: Example Issuer"].waitForExistence(timeout: 10))
        ui.assertExists(identifier: "wallet.claim.given_name")
        ui.assertExists(identifierPrefix: "wallet.claimImage.", timeout: 10)
        ui.assertExists(identifier: "wallet.claim.valid_to")
        XCTAssertTrue(app.staticTexts["17 Jun 2026, 00:00 \u{2068}(UTC)\u{2069}"].exists)
        ui.tapButton(identifier: "credential-technical-details", fallbackLabel: "Technical details")
        ui.assertExists(identifier: "wallet.claim.system_format")
        XCTAssertTrue(app.staticTexts["wallet.claimGroup.About_this_credential"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["No credential details available"].exists)
        XCTAssertTrue(app.staticTexts["dc+sd-jwt"].waitForExistence(timeout: 10))

        ui.openScanner()
        let resetOfferInput = ui.scanInput
        XCTAssertTrue(resetOfferInput.waitForExistence(timeout: 10))
        XCTAssertTrue(resetOfferInput.isEnabled)
        XCTAssertTrue(["", "Credential offer or request"].contains(resetOfferInput.value as? String))
        XCTAssertFalse(app.buttons["wallet.scanContinue"].isEnabled)

        ui.returnToWallet()
        ui.assertExists(identifierPrefix: "wallet.credentialCard.")
        XCTAssertTrue(app.staticTexts["Mobile Driving Licence"].waitForExistence(timeout: 10))

        ui.openWalletLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["OpenID4VP request URL"].exists)
        XCTAssertTrue(app.staticTexts["Example Verifier"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["wallet.presentationRequesterDetailsToggle"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["Message-level encryption"].exists)
        XCTAssertFalse(app.staticTexts["ECDH-ES"].exists)
        XCTAssertTrue(app.staticTexts["Review payment"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Amount"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["129.90"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["Currency"].exists)
        XCTAssertTrue(app.staticTexts["EUR"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Payee"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Example Merchant"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["wallet.verifierTechnicalDetailsToggle"].exists)
        assertPresentationActionsFollowReviewContent(app: app)

        XCTAssertTrue(app.staticTexts["Mobile Driving Licence"].firstMatch.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Information to share"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Given name"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Ada"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["Lovelace"].exists, "Unshared stored data must not appear in consent")
        XCTAssertFalse(app.buttons["Details"].exists)
        XCTAssertEqual(app.navigationBars.matching(identifier: "Share credentials").count, 1)
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isHittable)
        XCTAssertFalse(app.staticTexts["Presentation sent"].exists)
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.presentationCredentialToggle.")).firstMatch.exists,
            "A sole required credential is a summary, with no selection or information-navigation action")
        XCTAssertFalse(app.buttons["Credential information"].exists)
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isEnabled)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)

        XCTAssertTrue(app.staticTexts["Portrait"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["$.portrait"].exists)
        ui.assertExists(identifierPrefix: "wallet.claimImage.", timeout: 10)
        let image = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.claimImage.")).firstMatch
        revealReviewElement(image, in: app)
        ui.tapElement(identifierPrefix: "wallet.claimImage.")
        ui.assertExists(identifierPrefix: "wallet.claimImageViewer.", timeout: 10)
        XCTAssertTrue(app.images["Full-screen credential image"].waitForExistence(timeout: 10))
        ui.tapElement(identifierPrefix: "wallet.claimImageViewerClose.")
        XCTAssertFalse(app.images["Full-screen credential image"].waitForExistence(timeout: 1))
        XCTAssertTrue(app.staticTexts["Information to share"].waitForExistence(timeout: 10))
        ui.assertExists(identifierPrefix: "wallet.claimImage.", timeout: 10)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)

        ui.tapButton(identifier: "wallet.presentationSubmitButton", fallbackLabel: "Share")
        XCTAssertEqual(
            ui.waitForStatus(prefixes: ["Presentation sent", "Present failed"], timeout: 10),
            "Presentation sent"
        )
        waitForIdleResultDismissal(app)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationInput"].exists)
        XCTAssertFalse(app.staticTexts["Presentation sent"].isHittable)
        ui.openScanner()
        // Completed consent and feedback must not carry into a new flow.
        XCTAssertFalse(app.staticTexts["Presentation sent"].exists)
        XCTAssertFalse(app.buttons["wallet.presentationSubmitButton"].exists)
        XCTAssertFalse(app.buttons["wallet.presentationRejectButton"].exists)
        XCTAssertFalse(app.buttons["wallet.presentationNewButton"].exists)
        XCTAssertFalse(app.staticTexts["Example Verifier"].exists)
        let resetPresentationInput = ui.scanInput
        XCTAssertTrue(resetPresentationInput.waitForExistence(timeout: 10))
        XCTAssertTrue(resetPresentationInput.isEnabled)
        XCTAssertTrue(["", "Credential offer or request"].contains(resetPresentationInput.value as? String))
        XCTAssertFalse(app.buttons["wallet.scanContinue"].isEnabled)
    }

    func testInvalidRequestShowsTheErrorDestinationBeforeNotification() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid4vp://mock-invalid")
        let notify = app.buttons["wallet.presentationErrorNotifyButton"]
        XCTAssertTrue(notify.waitForExistence(timeout: 10))
        assertVerifierSummaryContains("Example Verifier", in: app)
        XCTAssertTrue(app.buttons["wallet.presentationErrorDismissButton"].exists)
        captureScreen("consent-invalid")
        let verifier = app.buttons["wallet.presentationRequesterDetailsToggle"]
        verifier.tap()
        XCTAssertTrue(app.staticTexts["https://verifier.example/report?session=a%2Fb"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Request signature verified"].exists)
        XCTAssertTrue(app.staticTexts["From the wallet’s registration"].exists)
        XCTAssertTrue(app.staticTexts["Required"].exists)
        XCTAssertTrue(app.staticTexts["The verifier can link a reported error to this request."].exists)
        verifier.tap()
        notify.tap()
        XCTAssertEqual(ui.waitForStatus(prefixes: ["Verifier notified", "Reject failed"], timeout: 10), "Verifier notified")
    }

    func testMdocReviewShowsTheVerifiersStatedRetentionForEachElement() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "none", "E2E_MOCK_MDOC_METADATA": "1"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid4vp://mock")
        for notice in [" · intends to keep", " · does not intend to keep"] {
            let row = app.staticTexts.matching(NSPredicate(format: "label ENDSWITH %@", notice)).firstMatch
            XCTAssertTrue(row.waitForExistence(timeout: 10))
            revealReviewElement(row, in: app)
        }
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isEnabled)
        captureScreen("consent-retention")
    }

    func testCombinedPresentationShowsTheIdentifierAndKeyBeforeSharing() {
        for (syntax, subject, key) in [
            ("did", "did:example:holder", "did:example:holder#signing"),
            ("jwk", "urn:ietf:params:oauth:jwk-thumbprint:sha-256:xx0BcA-wMohw8atYDJOe6peGModklG2wRHBlXHMvl0M",
             #"{"crv":"P-256","kty":"EC","x":"axfR8uEsQkf4vOblY6RA8ncDfYEt6zOg9KE5RdiYwpY","y":"T-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU"}"#),
        ] {
            let app = XCUIApplication()
            let ui = WalletE2EUI(app: app)
            ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "none", "E2E_MOCK_ID_TOKEN": syntax])
            XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
            ui.openDeepLink("openid4vp://mock")
            let identifier = app.buttons["review-sign-in-identifier"]
            revealReviewElement(identifier, in: app)
            XCTAssertTrue(identifier.label.contains(subject))
            XCTAssertTrue(identifier.label.contains("The verifier can use this identifier to recognize you again."))
            XCTAssertFalse(app.staticTexts[key].exists)
            identifier.tap()
            revealReviewElement(app.staticTexts[key], in: app)
            XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isEnabled)
            captureScreen("consent-\(syntax)")
            app.terminate()
        }
    }

    func testPresentationShowsUnencryptedResponseState() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_UNENCRYPTED_RESPONSE": "1",
        ])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )
        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)

        assertVerifierSummaryContains("Warning", in: app)
        captureScreen("consent-unencrypted")
        XCTAssertFalse(app.staticTexts["Not requested"].exists)
        XCTAssertFalse(app.staticTexts["Key management algorithm"].exists)
        XCTAssertFalse(app.staticTexts["Verifier key thumbprint"].exists)

        ui.tapButton(identifier: "wallet.presentationRequesterDetailsToggle", fallbackLabel: "Show Verifier details")
        let protection = app.descendants(matching: .any)["wallet.presentationResponseProtectionSection"].firstMatch
        XCTAssertTrue(protection.staticTexts["Not requested"].waitForExistence(timeout: 10))
        XCTAssertFalse(protection.staticTexts["Required"].exists)
        XCTAssertFalse(protection.staticTexts["Key management algorithm"].exists)
        XCTAssertFalse(protection.staticTexts["Verifier key thumbprint"].exists)
    }

    func testOrdinaryAndDifferentReplyAddressesRemainReviewable() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1", "E2E_MOCK_PAYMENT": "none"])
        XCTAssertEqual(ui.waitUntilWalletReady(timeout: 10), "Wallet ready")
        ui.openDeepLink("openid4vp://mock-signed")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
        assertVerifierSummaryContains("Example Verifier", in: app)
        XCTAssertEqual(app.buttons["wallet.presentationRejectButton"].label, "Reject")
        XCTAssertTrue(app.staticTexts["Ada"].waitForExistence(timeout: 10))
        let verifier = app.buttons["wallet.presentationRequesterDetailsToggle"]
        XCTAssertFalse(verifier.label.contains("Warning"))
        XCTAssertEqual(verifier.value as? String, "Collapsed")
        captureScreen("consent-ordinary")

        verifier.tap()
        XCTAssertTrue(app.staticTexts["https://verifier.example/response"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Reject sends a refusal to the verifier. Closing sends no response."].exists)
        captureScreen("consent-verifier-details")
        XCTAssertEqual(app.buttons["wallet.external.close"].label, "Close without replying")
        ui.tapButton(identifier: "wallet.external.close", fallbackLabel: "Close without replying")
        XCTAssertTrue(app.buttons["wallet.scanButton"].waitForExistence(timeout: 5))

        ui.openDeepLink("openid4vp://mock-different-destination")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)
        assertVerifierSummaryContains("Warning", in: app)
        let differentAddress = app.staticTexts["https://response.processor.example:8443/wallet/presentation/receive?transaction=partner%2Fsession"]
        XCTAssertFalse(differentAddress.exists)
        XCTAssertTrue(verifier.label.contains("Warning"))
        XCTAssertEqual(verifier.value as? String, "Collapsed")
        captureScreen("consent-different-destination")
        verifier.tap()
        XCTAssertTrue(differentAddress.waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Different reply destination"].exists)
    }

    private func assertVerifierSummaryContains(_ text: String, in app: XCUIApplication) {
        let verifier = app.buttons["wallet.presentationRequesterDetailsToggle"]
        XCTAssertTrue(verifier.waitForExistence(timeout: 5))
        XCTAssertTrue(verifier.label.contains(text) || app.staticTexts[text].exists, "Verifier summary should include \(text)")
    }

    func testPresentationWithoutVerifierDisplayKeepsClientIDInTechnicalDetails() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_DID_VERIFIER": "1",
        ])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)

        XCTAssertTrue(app.descendants(matching: .any)["wallet.presentationVerifierSection"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts[Self.didClientID].exists)
        ui.tapButton(identifier: "wallet.presentationRequesterDetailsToggle", fallbackLabel: "Show Verifier details")
        XCTAssertTrue(app.staticTexts[Self.didClientID].waitForExistence(timeout: 10))
    }

    func testClosingSharingReturnsToWalletBeforeANewRequest() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: ["E2E_MOCK_WALLET": "1"])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        XCTAssertTrue(app.staticTexts["Saved · 1"].waitForExistence(timeout: 10), app.debugDescription)

        ui.openWalletLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)

        XCTAssertTrue(app.staticTexts["Information to share"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)

        ui.returnToWallet()
        ui.assertExists(identifierPrefix: "wallet.credentialCard.")
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)

        ui.openWalletLink("openid4vp://mock")
        XCTAssertTrue(app.staticTexts["Example Verifier"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)
    }

    func testPresentationInformationUnionsDuplicateCredentialOptions() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [
            "E2E_MOCK_WALLET": "1",
            "E2E_MOCK_DUPLICATE_PRESENTATION_OPTIONS": "1",
        ])

        XCTAssertEqual(
            ui.waitUntilWalletReady(timeout: 10),
            "Wallet ready"
        )

        ui.openDeepLink("openid4vp://mock")
        XCTAssertTrue(ui.waitForPresentationReview(timeout: 10), app.debugDescription)

        XCTAssertFalse(app.switches["wallet.presentationDisclosureToggle.8:identity6:cred-112:$.given_name"].exists)
        XCTAssertFalse(app.switches["wallet.presentationDisclosureToggle.3:age6:cred-113:$.age_over_18"].exists)

        XCTAssertTrue(app.staticTexts["Identity disclosure"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Age disclosure"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Over 18"].waitForExistence(timeout: 10))
        XCTAssertEqual(app.staticTexts.matching(NSPredicate(format: "label == %@", "Identity disclosure")).count, 1)
        XCTAssertEqual(app.staticTexts.matching(NSPredicate(format: "label == %@", "Age disclosure")).count, 1)
        XCTAssertFalse(app.buttons["Details"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.credentialDetailsScreen"].exists)
    }

    private func assertPresentationActionsFollowReviewContent(app: XCUIApplication) {
        let verifier = app.descendants(matching: .any)["wallet.presentationVerifierSection"].firstMatch
        let credentialID = NSPredicate(format: "identifier BEGINSWITH %@", "wallet.presentationCredentialToggle.")
        let credential = app.descendants(matching: .any).matching(credentialID).firstMatch
        let share = app.buttons["wallet.presentationSubmitButton"]

        XCTAssertTrue(verifier.waitForExistence(timeout: 10), "Verifier name is missing")
        XCTAssertTrue(credential.waitForExistence(timeout: 10), "Shared credential card is missing")
        XCTAssertFalse(app.buttons.matching(credentialID).firstMatch.exists,
            "A sole required credential must be a non-interactive summary")
        XCTAssertTrue(share.waitForExistence(timeout: 10), "Share action is missing")
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationResponseProtectionSection"].firstMatch.exists)
        XCTAssertFalse(app.descendants(matching: .any)["wallet.presentationTechnicalDetailsSection"].firstMatch.exists)
        XCTAssertLessThan(
            verifier.frame.minY,
            credential.frame.minY,
            "Credential should follow verifier name"
        )
        // Longer requests can start the card below the viewport. The whole card must scroll clear of the fixed actions.
        revealReviewElement(credential, in: app)
    }

    private func receiveMockCredential(app: XCUIApplication, ui: WalletE2EUI) {
        ui.openWalletLink("openid-credential-offer://mock")
        XCTAssertTrue(ui.waitForOfferReview(timeout: 10), app.debugDescription)
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        XCTAssertTrue(app.staticTexts["Saved · 1"].waitForExistence(timeout: 10), app.debugDescription)
    }
}

@MainActor
final class WalletIdentitySetupUITests: XCTestCase {
    func testBackupResetRestoreAndRestartKeepTheOriginalKey() {
        continueAfterFailure = false
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        let environment = ["E2E_WALLET_ID": "recovery-ui-\(UUID().uuidString)"]
        ui.launch(environment: environment, initializeSigningIdentity: false)
        let setup = app.buttons.matching(identifier: "wallet.keySetupContinue").firstMatch
        XCTAssertTrue(setup.waitForExistence(timeout: 30))
        ui.tapButton(identifier: "wallet.keySetupEdit.recovery", fallbackLabel: "Signing key recovery")
        ui.tapButton(identifier: "wallet.keySetupChoice.recovery.1", fallbackLabel: "Back up with iCloud Keychain")
        ui.keySetupAction("Done").tap()
        ui.tapButton(identifier: "wallet.keySetupEdit.storage", fallbackLabel: "Key storage")
        XCTAssertTrue(app.staticTexts["Key storage"].firstMatch.waitForExistence(timeout: 10))
        XCTAssertEqual(app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Secure Enclave")).count, 0)
        capture("recoverable-key-storage", app: app)
        ui.keySetupAction("Done").tap()
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.approval"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["wallet.settingsButton"].isHittable)
        ui.keySetupAction("Create signing key").tap()
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        app.buttons["wallet.settingsTechnicalDetails"].tap()
        let keyID = app.staticTexts["wallet.settingsKeyId"].label
        XCTAssertFalse(app.staticTexts["wallet.settingsDid"].exists)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertFalse(keyID.isEmpty)
        app.buttons["wallet.settingsSigningKey"].tap()
        let accepted = " accepted a local copy. Delivery to another device is unconfirmed."
        let receipt = app.staticTexts.matching(NSPredicate(
            format: "label == %@", "iCloud Keychain" + accepted
        )).firstMatch
        XCTAssertTrue(receipt.waitForExistence(timeout: 10))
        let provider = "iCloud Keychain"
        capture("backup-receipt", app: app)
        app.navigationBars.buttons.firstMatch.tap()
        for _ in 0..<8 where !app.buttons["wallet.settingsReset"].isHittable { app.swipeUp() }
        ui.tapButton(identifier: "wallet.settingsReset", fallbackLabel: "Reset wallet")
        capture("reset-warning", app: app)
        app.buttons["Cancel"].tap()
        XCTAssertTrue(app.buttons["wallet.settingsReset"].exists)
        ui.tapButton(identifier: "wallet.settingsReset", fallbackLabel: "Reset wallet")
        app.alerts.buttons["wallet.settingsResetConfirm"].firstMatch.tap()
        XCTAssertTrue(app.descendants(matching: .any)["wallet.pinInput"].waitForExistence(timeout: 30))
        app.terminate()
        ui.launch(environment: environment, initializeSigningIdentity: false)
        XCTAssertTrue(setup.waitForExistence(timeout: 30))
        ui.tapButton(identifier: "wallet.keySetupEdit.recovery", fallbackLabel: "Signing key recovery")
        let next = ui.keySetupAction("Done")
        let restore = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", SHA256.hash(data: Data(keyID.utf8)).prefix(6).map { String(format: "%02x", $0) }.joined())).firstMatch
        for _ in 0..<20 {
            if restore.exists && restore.frame.minY < next.frame.minY - 120 && restore.frame.maxY > 240 { break }
            app.swipeUp()
        }
        XCTAssertTrue(restore.isHittable, "Original recovery record must be selectable")
        // Scroll to the matching key and wait for the list to settle before selecting it.
        var previousFrame = CGRect.zero
        let settled = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            let frame = restore.frame
            defer { previousFrame = frame }
            return frame == previousFrame
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [settled], timeout: 5), .completed)
        let visibleTop = max(restore.frame.minY, 180)
        let visibleBottom = min(restore.frame.maxY, next.frame.minY - 20)
        XCTAssertGreaterThan(visibleBottom, visibleTop)
        app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(
            dx: restore.frame.midX, dy: (visibleTop + visibleBottom) / 2
        )).tap()
        XCTAssertTrue(restore.isSelected)
        capture("selected-recovery-record", app: app)
        next.tap()
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.storage"].waitForExistence(timeout: 10))
        _ = ui.keySetupAction("Restore signing key")
        ui.tapButton(identifier: "wallet.onboardingImport", fallbackLabel: "Import wallet data")
        XCTAssertTrue(app.buttons["wallet.migrationImport"].waitForExistence(timeout: 10))
        app.buttons["Close"].firstMatch.tap()
        ui.keySetupAction("Restore signing key").tap()
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        app.buttons["wallet.settingsTechnicalDetails"].tap()
        XCTAssertEqual(app.staticTexts["wallet.settingsKeyId"].label, keyID)
        XCTAssertFalse(app.staticTexts["wallet.settingsDid"].exists)
        app.navigationBars.buttons.firstMatch.tap()
        capture("restored-key", app: app)
        app.terminate()
        ui.launch(environment: environment)
        ui.tapButton(identifier: "wallet.settingsButton", fallbackLabel: "Settings")
        app.buttons["wallet.settingsTechnicalDetails"].tap()
        XCTAssertEqual(app.staticTexts["wallet.settingsKeyId"].label, keyID)
        XCTAssertFalse(app.staticTexts["wallet.settingsDid"].exists)
        app.navigationBars.buttons.firstMatch.tap()
        app.buttons["wallet.settingsSigningKey"].tap()
        app.buttons["Delete key backup"].tap()
        capture("delete-recovery-warning", app: app)
        app.buttons["Cancel"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Delete key backup"].exists)
        app.buttons["Delete key backup"].tap()
        app.alerts.buttons["Delete key backup"].firstMatch.tap()
        let removed = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@",
            "\(provider) accepted the deletion locally. Other devices may still hold copies.")).firstMatch
        XCTAssertTrue(removed.waitForExistence(timeout: 20))
        app.buttons["Backup details"].tap()
        XCTAssertTrue(app.staticTexts["Signing key restored from \(provider)."].waitForExistence(timeout: 5))
        app.navigationBars.buttons.firstMatch.tap()
        for _ in 0..<8 where !app.buttons["wallet.settingsReset"].isHittable { app.swipeUp() }
        ui.tapButton(identifier: "wallet.settingsReset", fallbackLabel: "Reset wallet")
        app.alerts.buttons["wallet.settingsResetConfirm"].firstMatch.tap()
        XCTAssertTrue(app.descendants(matching: .any)["wallet.pinInput"].waitForExistence(timeout: 30))
    }

    private func capture(_ name: String, app: XCUIApplication) {
        captureScreen("wal749-\(name)")
    }

    func testSigningKeyCustomizationReturnsToSummaryWithoutCreatingAKey() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(initializeSigningIdentity: false)
        // The outgoing summary and incoming editor share an identifier during navigation.
        XCTAssertTrue(app.buttons["wallet.keySetupContinue"].waitForExistence(timeout: 20))
        for setting in ["recovery", "storage", "approval"] {
            ui.tapButton(identifier: "wallet.keySetupEdit.\(setting)", fallbackLabel: setting)
            let done = ui.keySetupAction("Done")
            XCTAssertFalse(app.buttons["wallet.settingsButton"].isHittable)
            done.tap()
            XCTAssertTrue(app.buttons["wallet.keySetupEdit.\(setting)"].waitForExistence(timeout: 10))
            _ = ui.keySetupAction("Create signing key")
        }
        XCTAssertFalse(app.buttons["wallet.settingsButton"].isHittable)
    }

    func testSetupBackAndCustomProviderConfirmation() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(initializeSigningIdentity: false)
        ui.tapButton(identifier: "wallet.keySetupEdit.storage", fallbackLabel: "Key storage")
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.005, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.45)))
        let row = app.buttons["wallet.keySetupEdit.Provider"]
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        XCTAssertTrue(app.buttons["wallet.provider.none"].waitForExistence(timeout: 10))
        capture("native-provider-choices", app: app)
        ui.tapButton(identifier: "wallet.provider.add", fallbackLabel: "Add a Wallet Provider")
        for (key, value) in [("name", "Example Provider"), ("origin", "https://provider.example"), ("service", "org.demo.provider")] {
            let field = app.textFields["wallet.provider.\(key)"]
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            field.typeText(value)
        }
        ui.tapButton(identifier: "wallet.provider.saveCustom", fallbackLabel: "Done")
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        XCTAssertTrue(row.label.contains("Example Provider"))
        capture("native-provider-summary", app: app)
        row.tap()
        ui.tapButton(identifier: "wallet.provider.edit", fallbackLabel: "Edit Wallet Provider")
        let name = app.textFields["wallet.provider.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 10))
        XCTAssertEqual(name.value as? String, "Example Provider")
        name.tap()
        name.typeText(" updated")
        ui.tapButton(identifier: "wallet.provider.saveCustom", fallbackLabel: "Done")
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        XCTAssertTrue(row.label.contains("updated"))
        XCTAssertEqual(app.buttons["wallet.keySetupContinue"].label, "Create signing key")
    }

    func testNativeIdentitySetupAndProtectionDetails() {
        let app = XCUIApplication()
        let ui = WalletE2EUI(app: app)
        ui.launch(initializeSigningIdentity: false)
        let create = app.buttons["wallet.keySetupContinue"]
        XCTAssertTrue(create.waitForExistence(timeout: 20))
        let setup = XCTAttachment(screenshot: app.screenshot())
        setup.name = "wal749-native-ios-identity-setup"
        setup.lifetime = .keepAlways
        add(setup)
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.recovery"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.storage"].exists)
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.approval"].exists)
        XCTAssertEqual(create.label, "Create signing key")
        create.tap()
        XCTAssertTrue(app.buttons["wallet.settingsButton"].waitForExistence(timeout: 20))
        app.buttons["wallet.settingsButton"].tap()
        let details = app.buttons["wallet.settingsSigningKey"]
        XCTAssertTrue(details.waitForExistence(timeout: 10))
        details.tap()
        XCTAssertTrue(app.staticTexts["No key backup recorded here."].waitForExistence(timeout: 10))
        let active = XCTAttachment(screenshot: app.screenshot())
        active.name = "wal749-native-ios-identity-details"
        active.lifetime = .keepAlways
        add(active)
        app.navigationBars.buttons.firstMatch.tap()
        capture("settings-root", app: app)
        ui.tapButton(identifier: "wallet.settingsTechnicalDetails", fallbackLabel: "Technical details")
        XCTAssertTrue(app.staticTexts["wallet.settingsKeyId"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["wallet.settingsDidCopy"].exists)
        ui.tapButton(identifier: "wallet.settingsKeyIdCopy", fallbackLabel: "Copy key ID")
        XCTAssertTrue(app.staticTexts["Copied"].waitForExistence(timeout: 3))
        XCTAssertFalse(app.staticTexts["wallet.settingsPublicJwk"].exists)
        capture("technical-copy", app: app)
        app.buttons["Show public key"].tap()
        XCTAssertTrue(app.staticTexts["wallet.settingsPublicJwk"].waitForExistence(timeout: 3))
        capture("technical-expanded", app: app)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertFalse(app.descendants(matching: .any)["wallet.settingsDigitalCredentialsApi"].exists)
        ui.tapButton(identifier: "wallet.settingsProximityPresentation", fallbackLabel: "Nearby sharing")
        capture("nearby-sharing", app: app)
        ui.tapButton(identifier: "wallet.settingsReaderAuthentication", fallbackLabel: "Reader authentication")
        XCTAssertTrue(app.descendants(matching: .any)["wallet.settingsReaderPolicyAllowUntrusted"].waitForExistence(timeout: 5))
        capture("reader-authentication", app: app)
        app.navigationBars.buttons.firstMatch.tap()
        ui.tapButton(identifier: "wallet.settingsConnectionMethod", fallbackLabel: "Connection method")
        capture("connection-method", app: app)
        #if targetEnvironment(simulator)
        // A physical device may have rotation lock enabled. Exercise layout
        // rotation on the simulator; the device run verifies the real key flow.
        XCUIDevice.shared.orientation = .landscapeLeft
        defer { XCUIDevice.shared.orientation = .portrait }
        let landscape = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            app.frame.width > app.frame.height
        }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [landscape], timeout: 5), .completed)
        XCTAssertTrue(app.descendants(matching: .any)["wallet.settingsProximityDefault"].waitForExistence(timeout: 5))
        capture("connection-landscape", app: app)
        #endif

    }
}
