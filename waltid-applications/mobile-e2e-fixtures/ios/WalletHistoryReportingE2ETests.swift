import Foundation
import XCTest

/// Shared by the SwiftUI and Compose UI test targets. The fixture owns the WRPAC and decodes the response.
@MainActor
final class WalletHistoryReportingE2ETests: XCTestCase {
    private let app = XCUIApplication()

    func testSignedRequestCanBeReviewedCancelledAndPurgedAfterRestart() async throws {
        continueAfterFailure = false
        guard let address = ProcessInfo.processInfo.environment["WALLET_HISTORY_FIXTURE_URL"] else {
            throw XCTSkip("Start the migration issuer and pass WALLET_HISTORY_FIXTURE_URL to the test runner.")
        }
        let base = try XCTUnwrap(URL(string: address))
        XCTAssertTrue(["127.0.0.1", "localhost"].contains(base.host))
        // The issuer advertises localhost even when the runner connects through 127.0.0.1.
        let issuerPort = try XCTUnwrap(base.port)
        let trust = try await response(base, "history/trust")
        let (profiles, _) = try await URLSession.shared.data(from: base.appendingPathComponent("profiles"))
        let walletID = "history-report-" + UUID().uuidString
        let environment = [
            "E2E_WALLET_ID": walletID, "WALLET_ID": walletID,
            "WALLET_SIGNING_PROTECTION_MODE": "disabled",
            "ATTESTATION_BASE_URL": "",
            "TRANSACTION_DATA_PROFILES_URL": base.appendingPathComponent("transaction-data-profiles").absoluteString,
            "WALLET_TEST_HTTP_ORIGIN": "http://localhost:\(issuerPort)",
            "WALLET_MIGRATION_PROFILES": String(decoding: profiles, as: UTF8.self),
            "WALLET_HISTORY_TEST_CA_PEM": try XCTUnwrap(trust["pem"] as? String),
        ]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: environment)
        XCTAssertTrue(element("wallet.transactionHistory").waitForExistence(timeout: 45))
        let offer = try await response(base, "offer/mixed")
        ui.openWalletLink(try XCTUnwrap(offer["credentialOffer"] as? String))
        XCTAssertTrue(element("wallet.offerAcceptButton").waitForExistence(timeout: 45))
        attachScreenshot(app, name: "Review PID and badge offer")
        ui.tapButton(identifier: "wallet.offerAcceptButton", fallbackLabel: "Accept")
        let done = app.buttons.matching(NSPredicate(format: "label == 'Done' OR identifier == 'wallet.resultDone'")).firstMatch
        if done.waitForExistence(timeout: 12), done.isHittable { done.tap() }
        ui.returnToWallet()
        XCTAssertTrue(prefix("wallet.credentialCard.").waitForExistence(timeout: 30))

        try await finishDeferredIssuance(ui, environment: environment, base: base)

        let request = try await response(base, "history/presentation")
        // Hand the signed request to the running wallet. Typing the entire URL through
        // the simulator keyboard can stall the scanner before history is exercised.
        ui.openDeepLink(try XCTUnwrap(request["request"] as? String))
        let share = element("wallet.presentationSubmitButton")
        XCTAssertTrue(share.waitForExistence(timeout: 45))
        try withholdBirthDateAndShare(share)
        let state = try XCTUnwrap(request["state"] as? String)
        let received = try await receivedFields(base, state: state)
        XCTAssertEqual(received, ["age_over_18", "given_name", "family_name"])

        app.terminate()
        ui.launch(environment: environment, initializeSigningIdentity: false)
        ui.tapButton(identifier: "wallet.transactionHistory", fallbackLabel: "Transaction history")

        let delete = element("history.delete")
        func openHistoryRow(_ row: XCUIElement) {
            row.tapAfterScrolling()
            // The verifier's name also appears in the list. Wait for the detail actions before scrolling.
            XCTAssertTrue(delete.waitForExistence(timeout: 10), app.debugDescription)
        }

        let event = prefix("history.row.")
        XCTAssertTrue(event.waitForExistence(timeout: 12))
        let shared = labelled("Shared identity details")
        XCTAssertTrue(shared.waitForExistence(timeout: 10), app.debugDescription)
        attachScreenshot(app, name: "Transaction history after sharing")
        openHistoryRow(shared)
        let parties = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Synthetic History Verifier"))
        reach(parties.allElementsBoundByIndex.first(where: \.isHittable))
        let card = prefix("history.card.")
        XCTAssertTrue(card.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(labelled("Test PID").exists)
        XCTAssertFalse(labelled("urn:eudi:pid:wal1874:test").exists)
        attachScreenshot(app, name: "Verified requester in saved sharing details")
        card.tapAfterScrolling()
        XCTAssertTrue(element("credential-technical-details").waitForExistence(timeout: 10), app.debugDescription)
        let childBack = element("history.back")
        if childBack.isHittable {
            childBack.tap()
        } else {
            try XCTUnwrap(app.navigationBars.buttons.allElementsBoundByIndex.first(where: \.isHittable)).tap()
        }
        XCTAssertTrue(card.waitForExistence(timeout: 10))
        let report = element("history.prepareReport")
        reach(labelled("Not shared"), above: report)
        XCTAssertTrue(report.isHittable && delete.isHittable)
        attachScreenshot(app, name: "Requested and shared fields")
        report.tapAfterScrolling()
        let forward = element("history.shareReceipt")
        reach(forward)
        XCTAssertTrue(element("history.signedData").exists)
        XCTAssertFalse(element("history.back").exists)
        XCTAssertFalse(delete.exists)
        XCTAssertFalse(card.exists)
        attachScreenshot(app, name: "Review signed receipt")
        forward.tapAfterScrolling()
        let activity = element("ActivityListView")
        XCTAssertTrue(activity.waitForExistence(timeout: 10), app.debugDescription)
        // UIKit presents either a popover or a sheet with its own close button.
        let popover = element("PopoverDismissRegion")
        if popover.waitForExistence(timeout: 2) {
            popover.tap()
        } else {
            let close = element("header.closeButton")
            XCTAssertTrue(close.wait(for: \.isHittable, toEqual: true, timeout: 10))
            close.tap()
        }
        XCTAssertTrue(activity.waitForNonExistence(timeout: 5))
        let cancelled = element("history.cancelReport")
        if cancelled.waitForExistence(timeout: 2), cancelled.isHittable { cancelled.tapAfterScrolling() }
        XCTAssertTrue(report.waitForExistence(timeout: 10), app.debugDescription)
        let back = element("history.back")
        if back.isHittable { back.tap() } else { app.buttons["Close"].tap() }
        XCTAssertTrue(labelled("Report cancelled").waitForExistence(timeout: 12), app.debugDescription)
        attachScreenshot(app, name: "Cancelled report in transaction history")
        app.selectHistoryFilter("Presentation", label: "Sharing")
        XCTAssertTrue(shared.waitForExistence(timeout: 10))
        attachScreenshot(app, name: "Sharing history after filtering")
        openHistoryRow(shared)
        delete.tapAfterScrolling()
        let confirmation = app.buttons.matching(NSPredicate(
            format: "identifier == 'history.confirmDelete' OR (label == 'Delete entry' AND identifier != 'history.delete')"
        )).firstMatch
        XCTAssertTrue(confirmation.waitForExistence(timeout: 8), app.debugDescription)
        confirmation.tapAfterScrolling()
        let empty = app.staticTexts.matching(NSPredicate(format: "label == 'No transactions'")).firstMatch
        XCTAssertTrue(empty.waitForExistence(timeout: 15))
        app.terminate()
        ui.launch(environment: environment, initializeSigningIdentity: false)
        if !element("history.filter").exists {
            ui.tapButton(identifier: "wallet.transactionHistory", fallbackLabel: "Transaction history")
        }
        XCTAssertTrue(empty.waitForExistence(timeout: 12))
        app.selectHistoryFilter("DPAReport", label: "Reports")
        XCTAssertTrue(event.waitForExistence(timeout: 10))
        openHistoryRow(event)
        reach(app.staticTexts.matching(NSPredicate(format: "label == 'Cancelled'")).firstMatch)
    }

    private func finishDeferredIssuance(_ ui: WalletE2EUI, environment: [String: String], base: URL) async throws {
        func counts() async throws -> [String: Int] {
            let stats = try await response(base, "counts")
            return try XCTUnwrap(stats["protocolRequests"] as? [String: Int])
        }
        let before = try await counts()
        app.terminate()
        ui.launch(environment: environment, initializeSigningIdentity: false)
        let issuance = firstIssuanceEvent(app, ui: ui)
        let original = issuance.identifier
        issuance.tap()
        let pending = prefix("history.pending.")
        reach(pending)
        XCTAssertTrue(prefix("history.card.").exists)
        for name in ["Migration Test Issuer", "Test PID", "Staff badge"] {
            XCTAssertTrue(labelled(name).exists, name)
        }
        attachScreenshot(app, name: "Saved PID and pending badge")
        pending.tapAfterScrolling()
        let resume = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'issuance-resume-' OR label == 'Check with issuer'")).firstMatch
        XCTAssertTrue(resume.waitForExistence(timeout: 10), app.debugDescription)
        reach(resume)
        let afterInspection = try await counts()
        XCTAssertEqual(before, afterInspection)
        resume.tapAfterScrolling()
        XCTAssertTrue(resume.waitForNonExistence(timeout: 15))
        XCTAssertTrue(pending.waitForNonExistence(timeout: 10))
        let afterResume = try await counts()
        XCTAssertEqual(afterResume["/deferred"], (before["/deferred"] ?? 0) + 1)
        let cards = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", "history.card."))
        XCTAssertTrue(cards.element(boundBy: 1).waitForExistence(timeout: 10), app.debugDescription)
        attachScreenshot(app, name: "Both credentials saved")
        app.terminate()
        ui.launch(environment: environment, initializeSigningIdentity: false)
        XCTAssertTrue(cards.element(boundBy: 1).waitForExistence(timeout: 15), app.debugDescription)
        XCTAssertFalse(pending.exists)
        let back = element("history.back")
        if back.isHittable { back.tap() } else { app.buttons["Close"].tap() }
        XCTAssertTrue(element(original).waitForExistence(timeout: 10))
        ui.tapButton(identifier: "history.close", fallbackLabel: "Back to wallet")
        XCTAssertTrue(element("wallet.transactionHistory").waitForExistence(timeout: 10))
    }

    private func withholdBirthDateAndShare(_ share: XCUIElement) throws {
        // Native and Compose can start with different choices. Withhold the only optional field.
        let birthDate = app.descendants(matching: .any).matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND identifier CONTAINS %@", "wallet.presentationDisclosureToggle.", "birth_date"
        )).firstMatch
        reach(birthDate, above: share)
        func selected() -> Bool? {
            guard birthDate.exists, birthDate.isEnabled else { return nil }
            if let value = birthDate.value as? NSNumber { return value.boolValue }
            switch (birthDate.value as? String)?.components(separatedBy: " · ").first {
            case "1", "Shared": return true
            case "0", "Not shared": return false
            default: return nil
            }
        }
        let ready = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in selected() != nil }, object: nil)
        guard XCTWaiter.wait(for: [ready], timeout: 10) == .completed else {
            return XCTFail("Birth date choice unavailable: " + birthDate.description)
        }
        if try XCTUnwrap(selected()) { birthDate.tapAfterScrolling() }
        let withheld = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            selected() == false && share.isEnabled
        }, object: nil)
        guard XCTWaiter.wait(for: [withheld], timeout: 10) == .completed else {
            return XCTFail("Birth date still selected: " + birthDate.description)
        }
        attachScreenshot(app, name: "Review with birth date withheld")
        share.tap()
    }

    private func labelled(_ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    private func element(_ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    private func prefix(_ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", id)).firstMatch
    }

    private func reach(_ match: @autoclosure () -> XCUIElement?, above action: XCUIElement? = nil) {
        // XCTest can hit part of a row while its centre is still behind the footer.
        func visible() -> Bool {
            // Re-evaluate after scrolling. A sheet can leave a hidden match behind it.
            guard let element = match(), element.isHittable else { return false }
            return element.frame.maxY <= (action?.frame.minY ?? .infinity)
        }
        for _ in 0..<10 {
            if visible() { return }
            app.swipeUp(velocity: .slow)
        }
        XCTAssertTrue(visible(), "Control unavailable: " + (match()?.description ?? "no hittable match"))
    }

    private func response(_ base: URL, _ path: String) async throws -> [String: Any] {
        let (data, response) = try await URLSession.shared.data(from: base.appendingPathComponent(path))
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func receivedFields(_ base: URL, state: String) async throws -> Set<String> {
        let url = base.appendingPathComponent("history/result").appendingPathComponent(state)
        for _ in 0..<18 {
            let (data, response) = try await URLSession.shared.data(from: url)
            if (response as? HTTPURLResponse)?.statusCode == 200,
               let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
               let fields = json["fields"] as? [String], !fields.isEmpty { return Set(fields) }
            try await Task.sleep(nanoseconds: 500_000_000)
        }
        return []
    }
}

// A Compose sheet can report a hittable row before it reaches its final position.
@MainActor
extension XCUIElement {
    func tapAfterScrolling() {
        let control = self
        var previous = CGRect.null
        let settled = waitForWalletAccessibility(timeout: 8) {
            let frame = control.frame
            defer { previous = frame }
            return !frame.isEmpty && frame == previous && control.isHittable
        }
        guard settled else {
            return XCTFail("History control did not settle at a hittable position after scrolling")
        }
        control.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
    }
}

@MainActor
private extension XCUIApplication {
    func selectHistoryFilter(_ type: String, label: String) {
        let filter = descendants(matching: .any)["history.filter"].firstMatch
        XCTAssertTrue(filter.waitForExistence(timeout: 12))
        filter.tap()
        let option = descendants(matching: .any).matching(NSPredicate(
            format: "identifier == %@ OR label == %@", "history.filter." + type, label
        )).firstMatch
        XCTAssertTrue(option.waitForExistence(timeout: 10))
        option.tap()
    }
}

@MainActor
extension XCTestCase {
    func checkEmptyHistoryClock(walletIDKey: String) {
        let app = XCUIApplication()
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityM"]
        let ui = WalletE2EUI(app: app)
        ui.launch(environment: [walletIDKey: "empty-history-\(UUID().uuidString)",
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
        let filter = app.descendants(matching: .any)["history.filter"].firstMatch
        XCTAssertTrue(waitForWalletAccessibility(timeout: 10) { filter.exists }, "History filter did not appear")
    }

    func firstIssuanceEvent(_ app: XCUIApplication, ui: WalletE2EUI) -> XCUIElement {
        ui.tapButton(identifier: "wallet.transactionHistory", fallbackLabel: "Transaction history")
        app.selectHistoryFilter("CredentialIssuance", label: "Issuance")
        let event = app.descendants(matching: .any).matching(
            NSPredicate(format: "identifier BEGINSWITH %@", "history.row.")
        ).firstMatch
        XCTAssertTrue(event.waitForExistence(timeout: 10))
        return event
    }

    func attachScreenshot(_ app: XCUIApplication, name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
