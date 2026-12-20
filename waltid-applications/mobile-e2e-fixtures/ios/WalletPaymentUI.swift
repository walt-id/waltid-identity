import XCTest
#if canImport(TestHelpers)
import TestHelpers
#endif

/// Shared assertions over the real payment review in both iOS demos.
@MainActor
extension XCTestCase {
    func reviewPublicPayment(_ app: XCUIApplication, payment: DemoPayment, capturePrefix: String) {
        func text(_ value: String) -> XCUIElement {
            // Compose exposes section headings as accessibility elements other than static text.
            app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", value)).firstMatch
        }
        let consent = app.descendants(matching: .any).matching(identifier: "payment-consent").firstMatch
        let blocked = app.descendants(matching: .any).matching(identifier: "payment-consent-blocked").firstMatch
        // Compose can omit off-screen nodes until the review scrolls past the reply destination.
        if !consent.exists && !blocked.exists {
            revealPaymentElement(text("Confirm this payment"), in: app)
        }
        guard consent.waitForExistence(timeout: 60) else {
            XCTFail(blocked.exists ? "Payment consent is blocked" : "Payment consent is missing")
            return
        }
        for value in ["Confirm this payment", "Super Store", "merchant-001", "Payee ID", "Amount", "11.56", "EUR",
                      "Check the payee, amounts, timing and recurring terms before confirming."] {
            revealPaymentElement(text(value), in: app)
        }
        XCTAssertFalse(app.images["payment-payee-logo"].exists, "A failed logo must leave no placeholder")
        XCTAssertFalse(app.staticTexts["Payee logo"].exists)
        XCTAssertFalse(app.staticTexts["Currency"].exists)
        revealPaymentElement(text("Super Store"), in: app, searchAbove: true)
        captureGallery(app, name: "\(capturePrefix)-main")
        if payment != .minimal {
            let payee = app.descendants(matching: .any).matching(identifier: "payment-payee-details-toggle").firstMatch
            revealPaymentElement(payee, in: app)
            payee.tap()
            let website = app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "https://example.com ↗")).firstMatch
            revealPaymentElement(website, in: app)
            website.tap()
            XCTAssertTrue(XCUIApplication(bundleIdentifier: "com.apple.mobilesafari").wait(for: .runningForeground, timeout: 15))
            app.activate()
            guard app.wait(for: .runningForeground, timeout: 15) else {
                XCTFail("Wallet did not return to the foreground after visiting the payee website")
                return
            }
            revealPaymentElement(website, in: app)
            revealPaymentElement(payee, in: app, searchAbove: true)
            payee.tap()
            XCTAssertTrue(website.waitForNonExistence(timeout: 5), "Collapsing payee details must hide the website")
            for value in payment == .scheduled ? ["Payment timing", "Execution date and time"] :
                ["Payment timing", "First payment", "Last payment", "Monthly", "Payment terms",
                 "9007199254740993.01", "-1.23", "Annual percentage rate", "0.1234567890123456789"] {
                revealPaymentElement(text(value), in: app)
            }
            let details = app.descendants(matching: .any).matching(identifier: "payment-details-toggle").firstMatch
            // XCTest's default tap can miss the Compose disclosure even when it is visible.
            let detailsCenter = details.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            revealPaymentElement(details, in: app)
            detailsCenter.tap()
            for value in ["Example Payments Ltd", "Estimated amount", "wal-1665-\(payment.rawValue)"] {
                revealPaymentElement(text(value), in: app)
            }
            for value in ["No", "Yes"] {
                revealPaymentElement(app.staticTexts.matching(NSPredicate(format: "label == %@", value)).firstMatch, in: app)
            }
            captureGallery(app, name: "\(capturePrefix)-details")
            revealPaymentElement(details, in: app, searchAbove: true)
            detailsCenter.tap()
            XCTAssertTrue(text("Example Payments Ltd").waitForNonExistence(timeout: 5), "Details must collapse without submitting")
        }
        XCTAssertTrue(app.buttons["wallet.presentationRejectButton"].isEnabled)
        XCTAssertTrue(app.buttons["wallet.presentationSubmitButton"].isEnabled,
                      "Payment confirmation must remain available after review and return from the payee website")
    }

    private func revealPaymentElement(_ element: XCUIElement, in app: XCUIApplication, searchAbove: Bool = false) {
        // Compose static text has no activation point. Keep the field clear of the fixed bars.
        let viewport = app.frame.insetBy(dx: 0, dy: 120)
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.35))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7))
        func drag(from origin: XCUICoordinate, to destination: XCUICoordinate) {
            // Release after the drag stops so Compose does not consume the next tap to stop a fling.
            origin.press(forDuration: 0.05, thenDragTo: destination, withVelocity: .default, thenHoldForDuration: 0.2)
        }
        // Follow the field instead of scrolling back to the top for each assertion.
        // If it has no frame yet, search in review order first, then sweep back.
        let firstPass = 12
        let maxDrags = firstPass * 3
        for attempt in 0...maxDrags {
            let frame = (try? element.snapshot().frame) ?? .zero
            if !frame.isEmpty && frame.minY >= viewport.minY && frame.maxY <= viewport.maxY { return }
            guard attempt < maxDrags else { break }
            let fallbackAbove = attempt < firstPass ? searchAbove : !searchAbove
            let above = frame.isEmpty ? fallbackAbove : frame.minY < viewport.minY
            if above {
                drag(from: start, to: end)
            } else {
                drag(from: end, to: start)
            }
        }
        XCTFail("Payment field/control is not visible: \(element)")
    }
}
