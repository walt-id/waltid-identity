import Foundation
import XCTest
import TestHelpers

@MainActor
final class WalletE2EUI {
    let app: XCUIApplication
    private let pin = "1234"

    init(app: XCUIApplication) {
        self.app = app
    }

    // The summary and the pushed detail page share a footer identifier during navigation.
    func keySetupAction(_ title: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let button = app.buttons.matching(identifier: "wallet.keySetupContinue")
            .matching(NSPredicate(format: "label == %@", title)).firstMatch
        XCTAssertTrue(button.wait(for: \.isHittable, toEqual: true, timeout: 10), title, file: file, line: line)
        XCTAssertTrue(button.wait(for: \.isEnabled, toEqual: true, timeout: 10), title, file: file, line: line)
        return button
    }

    func completeKeySetupIfNeeded() {
        let button = app.buttons["wallet.keySetupContinue"]
        guard button.waitForExistence(timeout: 10) else { return }
        XCTAssertTrue(app.buttons["wallet.keySetupEdit.storage"].waitForExistence(timeout: 10))
        keySetupAction("Create signing key").tap()
    }

    func launch(attestation: [String: String] = [:], environment: [String: String] = [:],
                initializeSigningIdentity: Bool = true, unlock: Bool = true) {
        app.launchEnvironment["E2E_WALLET_ID"] = app.launchEnvironment["E2E_WALLET_ID"] ?? "e2e-\(UUID().uuidString)"
        app.launchEnvironment["WALLET_SIGNING_PROTECTION_MODE"] =
            app.launchEnvironment["WALLET_SIGNING_PROTECTION_MODE"] ?? "disabled"
        for (key, value) in attestation {
            app.launchEnvironment[key] = value
        }
        for (key, value) in environment {
            app.launchEnvironment[key] = value
        }
        if app.launchEnvironment["E2E_MOCK_WALLET"] == "1" {
            addCredentialImageFixtures()
            addCredentialStatusFixture()
        }
        app.launch()
        guard unlock else { return }
        unlockWallet()
        if initializeSigningIdentity && app.launchEnvironment["E2E_MOCK_WALLET"] != "1" {
            completeKeySetupIfNeeded()
        }
    }

    private func addCredentialStatusFixture() {
        guard app.launchEnvironment["E2E_MOCK_STATUS_JSON"] == nil else { return }
        do {
            let url = try XCTUnwrap(Bundle(for: WalletE2EUI.self).url(
                forResource: "credential-status", withExtension: "json"
            ))
            let root = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
            let values = try XCTUnwrap(root["values"] as? [String: [String: Any]])
            let value = try XCTUnwrap(values[app.launchEnvironment["E2E_MOCK_STATUS"] ?? "not_provided"])
            let records: [[String: Any]] = try ["cred-1", "photo-id-1"].map { id in
                ["reference": ["storeIndex": 0, "credentialId": id],
                 "status": try XCTUnwrap(value["status"]), "presentation": try XCTUnwrap(value["presentation"])]
            }
            let evaluatedAt = try XCTUnwrap(value["evaluatedAt"])
            var snapshot: [String: Any] = ["evaluatedAt": evaluatedAt, "credentials": records, "refreshing": []]
            if app.launchEnvironment["E2E_MOCK_STATUS_NOTIFICATION"] == "1" {
                let presentation = try XCTUnwrap(value["presentation"] as? [String: Any])
                let checkedAt = try XCTUnwrap(presentation["lastCheckedAt"] as? String)
                var notices: [[String: Any]] = [[
                    "reference": ["storeIndex": 0, "credentialId": "cred-1"],
                    "version": "revoked-v1", "kind": "REVOKED", "checkedAt": checkedAt, "historical": false,
                ]]
                if app.launchEnvironment["E2E_MOCK_STATUS_QUEUE"] == "1" {
                    notices.append([
                        "reference": ["storeIndex": 0, "credentialId": "photo-id-1"],
                        "version": "revoked-v2", "kind": "REVOKED", "checkedAt": checkedAt, "historical": false,
                    ])
                }
                snapshot["pendingNotices"] = notices
            }
            let data = try JSONSerialization.data(withJSONObject: snapshot)
            app.launchEnvironment["E2E_MOCK_STATUS_JSON"] = String(decoding: data, as: UTF8.self)
        } catch { XCTFail("Could not load the shared credential status fixture: \(error)") }
    }

    private func addCredentialImageFixtures() {
        let fixtures = [
            ("E2E_MOCK_PORTRAIT_DATA_URL", "synthetic-portrait", "jpg", "image/jpeg"),
            ("E2E_MOCK_SIGNATURE_DATA_URL", "synthetic-signature", "png", "image/png"),
            (
                "E2E_MOCK_VERIFICATION_DOCUMENT_DATA_URL",
                "synthetic-verification-document",
                "jpg",
                "image/jpeg"
            ),
        ]

        for (environmentKey, resourceName, resourceExtension, mimeType) in fixtures
            where app.launchEnvironment[environmentKey] == nil {
            guard let url = Bundle(for: WalletE2EUI.self).url(
                forResource: resourceName,
                withExtension: resourceExtension
            ), let data = try? Data(contentsOf: url) else {
                XCTFail("Missing credential image fixture: \(resourceName).\(resourceExtension)")
                continue
            }
            app.launchEnvironment[environmentKey] = "data:\(mimeType);base64,\(data.base64EncodedString())"
        }
    }

    func waitForOfferReview(timeout: TimeInterval) -> Bool {
        let accept = app.buttons["wallet.offerAcceptButton"]
        let failed = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "Receive failed")).firstMatch
        let prepared = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in accept.exists || failed.exists }, object: nil)
        return XCTWaiter.wait(for: [prepared], timeout: timeout) == .completed && accept.exists
    }

    func waitForPresentationReview(timeout: TimeInterval) -> Bool {
        app.buttons["wallet.presentationSubmitButton"].waitForExistence(timeout: timeout)
    }

    func waitForStatus(prefixes: [String], timeout: TimeInterval) -> String? {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let status = latestStatus(prefixes: prefixes) {
                return status
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.4))
        }
        return nil
    }

    func latestStatus(prefixes: [String]) -> String? {
        guard let elements = walletSnapshotElements() else { return nil }
        return latestStatus(prefixes: prefixes, elements: elements)
    }

    func waitUntilWalletReady(timeout: TimeInterval) -> String? {
        waitForPreparedWallet(app, timeout: timeout)
    }

    private func walletSnapshotElements() -> [any XCUIElementSnapshot]? {
        let snapshot: any XCUIElementSnapshot
        do {
            snapshot = try app.snapshot()
        } catch {
            XCTFail("Could not capture wallet status: \(error)")
            return nil
        }
        var pending = [snapshot]
        var elements: [any XCUIElementSnapshot] = []
        while let element = pending.popLast() {
            elements.append(element)
            pending.append(contentsOf: element.children.reversed())
        }
        return elements
    }

    private func latestStatus(prefixes: [String], elements: [any XCUIElementSnapshot]) -> String? {
        // Read immutable attributes from one snapshot; the live banner can vanish between queries.
        let taggedValues = elements.filter { $0.identifier == "wallet.status" }
            .flatMap { [$0.label, $0.value as? String].compactMap { $0 } }
        let labels = elements.filter { $0.elementType == .staticText }.map(\.label)
        for candidates in [taggedValues, labels] {
            for prefix in prefixes {
                if let match = candidates.first(where: { $0.hasPrefix(prefix) }) {
                    return match
                }
            }
        }
        return nil
    }

    func openDeepLink(_ value: String) {
        guard let url = URL(string: value) else {
            XCTFail("Invalid deep link URL")
            return
        }
        // Use the same system handoff as Compose; app.open would relaunch the wallet.
        XCUIDevice.shared.system.open(url)
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 10))
    }

    private func waitForTextInputValue(in input: XCUIElement, value: String, timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        // A short predicate waiter can interrupt the accessibility query itself before it returns.
        repeat {
            if input.exists, let actual = input.value as? String,
                actual == value || (value.isEmpty && actual == input.placeholderValue) {
                return true
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.4))
        } while Date() < deadline
        return false
    }

    func textInput(identifier: String, fallbackLabel: String) -> XCUIElement {
        firstExisting([
            app.textFields[identifier],
            app.secureTextFields[identifier],
            app.textViews[identifier],
            app.textFields[fallbackLabel],
            app.secureTextFields[fallbackLabel],
            app.textViews[fallbackLabel],
        ])
    }

    func tapButton(identifier: String, fallbackLabel: String) {
        let button = firstExisting([
            app.buttons[identifier],
            app.buttons[fallbackLabel],
        ])
        XCTAssertTrue(button.waitForExistence(timeout: 20), "Button not found: \(identifier)")
        makeHittable(button)
        XCTAssertTrue(button.isHittable, "Button is not hittable: \(identifier)")
        button.tap()
    }

    func assertExists(identifierPrefix: String, timeout: TimeInterval = 20) {
        let element = firstElement(identifierPrefix: identifierPrefix)
        XCTAssertTrue(element.waitForExistence(timeout: timeout), "Element not found with identifier prefix: \(identifierPrefix)")
    }

    func assertExists(identifier: String, timeout: TimeInterval = 20) {
        let element = app.descendants(matching: .any)[identifier]
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if element.exists || element.waitForExistence(timeout: 0.5) {
                return
            }
            app.swipeUp()
        }
        XCTAssertTrue(element.exists, "Element not found with identifier: \(identifier)")
    }

    func tapElement(identifierPrefix: String, in container: XCUIElement? = nil, timeout: TimeInterval = 20) {
        guard let element = waitForHittableElement(identifierPrefix: identifierPrefix,
            in: container ?? app, timeout: timeout) else {
            XCTFail("Element not found or not hittable with identifier prefix: \(identifierPrefix)\n\(app.debugDescription)")
            return
        }
        element.tap()
    }

    func tapElement(identifier: String, timeout: TimeInterval = 20) {
        let element = app.descendants(matching: .any)[identifier]
        XCTAssertTrue(element.waitForExistence(timeout: timeout), "Element not found with identifier: \(identifier)")
        makeHittable(element)
        XCTAssertTrue(element.isHittable, "Element is not hittable with identifier: \(identifier)")
        element.tap()
    }

    func claimImageIdentifier(path: String) -> String {
        "wallet.claimImage.\(path.identifierSegment)"
    }

    func tapNavigationBack() {
        let close = app.buttons["wallet.detailsBack"]
        if close.waitForExistence(timeout: 2) {
            close.tap()
            return
        }
        // Home stays mounted beneath a task sheet. Use the foreground navigation bar.
        let navigationBar = app.navigationBars.allElementsBoundByIndex.last(where: \.isHittable)
        let button = navigationBar?.buttons.firstMatch ?? app.navigationBars.buttons.firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 20), "Navigation back button not found")
        button.tap()
    }

    func returnToWallet() {
        let home = app.buttons["wallet.scanButton"]
        for _ in 0..<6 {
            // Untouched successes can disappear between an AX lookup and a tap.
            // Tests that retain a result complete it explicitly before returning here.
            if app.buttons["issuance-done"].exists || app.buttons["wallet.presentationDone"].exists {
                waitForIdleResultDismissal(app)
                return
            }
            let identifiers = ["wallet-detail-close",
                "wallet.external.close", "wallet.detailsBack", "wallet.flowBack", "wallet.settingsBack"]
            if let button = identifiers.map({ app.buttons[$0] }).first(where: { $0.exists && $0.isHittable }) {
                button.tap()
            } else if home.exists && home.isHittable {
                return
            } else {
                // Closing the foreground flow normally owns keyboard teardown. Discover a
                // keyboard only when no usable Close/Back or Home action is available.
                dismissKeyboardIfPresent()
                if home.exists && home.isHittable { return }
                tapNavigationBack()
            }
        }
        XCTAssertTrue(home.exists && home.isHittable, "Wallet home did not appear: \(app.debugDescription)")
    }

    func openScanner() {
        returnToWallet()
        tapButton(identifier: "wallet.scanButton", fallbackLabel: "Scan QR code")
        XCTAssertTrue(app.buttons["wallet.scanMode"].waitForExistence(timeout: 10))
        // A simulator may report the camera unavailable; manual entry is then already offered.
        if !textInput(identifier: "wallet.scanInput", fallbackLabel: "Credential offer or request").exists {
            tapButton(identifier: "wallet.scanMode", fallbackLabel: "Enter a link")
        }
        XCTAssertTrue(textInput(identifier: "wallet.scanInput", fallbackLabel: "Credential offer or request").waitForExistence(timeout: 10))
    }

    /// Exercise the same automatic routing as a pasted or scanned user link.
    func openWalletLink(_ value: String) {
        openScanner()
        replaceText(in: textInput(identifier: "wallet.scanInput", fallbackLabel: "Credential offer or request"), value: value)
        tapButton(identifier: "wallet.scanContinue", fallbackLabel: "Continue")
    }

    func replaceText(in element: XCUIElement, value: String) {
        XCTAssertTrue(element.waitForExistence(timeout: 20), "Input element not found")
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "enabled == true"), object: element)
        guard XCTWaiter.wait(for: [enabled], timeout: 20) == .completed else {
            XCTFail("Input did not become enabled: \(element.identifier)")
            return
        }
        makeHittable(element)
        XCTAssertTrue(element.isHittable, "Input element is not hittable")
        element.tap()

        if let currentValue = element.value as? String {
            let placeholder = element.placeholderValue ?? ""
            if !currentValue.isEmpty && currentValue != placeholder {
                element.typeKey("a", modifierFlags: .command)
                element.typeText(XCUIKeyboardKey.delete.rawValue)
            }
        }

        let identifier = element.identifier
        let scannerInput = identifier == "wallet.scanInput"
        let verifyEnteredValue = element.elementType != .secureTextField
        element.typeText(value)
        if verifyEnteredValue {
            for attempt in 0..<2 {
                if waitForTextInputValue(in: element, value: value, timeout: 2) {
                    break
                }
                guard attempt == 0 else {
                    XCTFail("Input did not retain the requested text: \(element.identifier)")
                    return
                }
                element.typeKey("a", modifierFlags: .command)
                element.typeText(value)
            }
        }
        // Scanner Go starts resolution. Keep the draft editable until the caller chooses Continue.
        // PIN fields submit on the fourth digit and can change their AX identity before typing returns.
        if !scannerInput && identifier != "wallet.pinInput" && identifier != "wallet.pinConfirmationInput" {
            submitFocusedInput(element)
        }
    }

    private func makeHittable(_ element: XCUIElement) {
        guard element.exists else {
            return
        }

        let input = [XCUIElement.ElementType.textField, .secureTextField, .textView].contains(element.elementType)
        let footer = app.otherElements["wallet.footer"]
        func uncoveredAndHittable() -> Bool {
            let frame = element.frame
            let coveredInput = input && footer.exists && footer.frame.contains(CGPoint(x: frame.midX, y: frame.midY))
            return element.isHittable && !coveredInput
        }
        for _ in 0..<6 {
            if uncoveredAndHittable() { return }
            app.swipeUp()
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        for _ in 0..<6 {
            if uncoveredAndHittable() { return }
            app.swipeDown()
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        XCTAssertTrue(uncoveredAndHittable(), "Element remains covered after scrolling: \(element.identifier)")
    }

    private func dismissKeyboardIfPresent() {
        guard app.keyboards.firstMatch.exists else {
            return
        }

        let doneButton = app.toolbars.buttons["Done"]
        if doneButton.exists && doneButton.isHittable {
            doneButton.tap()
        } else {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.1)).tap()
        }
        RunLoop.current.run(until: Date().addingTimeInterval(0.3))
    }

    private func submitFocusedInput(_ element: XCUIElement) {
        guard element.exists && element.isEnabled else { return }
        let doneButton = app.toolbars.buttons["Done"]
        if doneButton.exists && doneButton.isHittable {
            doneButton.tap()
        } else {
            element.typeText(XCUIKeyboardKey.return.rawValue)
        }
        RunLoop.current.run(until: Date().addingTimeInterval(0.3))
    }

    private func firstElement(identifierPrefix: String, in container: XCUIElement? = nil) -> XCUIElement {
        let predicate = NSPredicate(format: "identifier BEGINSWITH %@", identifierPrefix)
        return (container ?? app).descendants(matching: .any).matching(predicate).firstMatch
    }

    private func waitForHittableElement(identifierPrefix: String, in container: XCUIElement,
        timeout: TimeInterval) -> XCUIElement? {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if container.exists {
                if let hittable = firstHittableElement(identifierPrefix: identifierPrefix, in: container) {
                    return hittable
                }
                if firstElement(identifierPrefix: identifierPrefix, in: container).exists {
                    app.swipeUp()
                }
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return container.exists ? firstHittableElement(identifierPrefix: identifierPrefix, in: container) : nil
    }

    private func firstHittableElement(identifierPrefix: String, in container: XCUIElement) -> XCUIElement? {
        let predicate = NSPredicate(format: "identifier BEGINSWITH %@", identifierPrefix)
        return container.descendants(matching: .any)
            .matching(predicate)
            .allElementsBoundByIndex
            .first { element in
                guard element.exists, element.isHittable, element.isEnabled else { return false }
                return true
            }
    }

    private func firstExisting(_ elements: [XCUIElement]) -> XCUIElement {
        for element in elements where element.exists {
            return element
        }
        return elements[0]
    }

    func unlockWallet() {
        let pinInput = textInput(identifier: "wallet.pinInput", fallbackLabel: "PIN")
        guard pinInput.waitForExistence(timeout: 10) else { return }
        let creating = app.staticTexts["Step 1 of 2"].exists
        replaceText(in: pinInput, value: pin)
        var submittedInput = pinInput
        if creating {
            let confirmation = textInput(identifier: "wallet.pinConfirmationInput", fallbackLabel: "Confirm PIN")
            XCTAssertTrue(confirmation.waitForExistence(timeout: 10), app.debugDescription)
            XCTAssertFalse(pinInput.exists, "Choose and Confirm must be separate screens")
            replaceText(in: confirmation, value: pin)
            submittedInput = confirmation
        }
        // Verification and its keyboard transition are separate asynchronous operations.
        guard submittedInput.waitForNonExistence(timeout: 10) else {
            XCTFail("PIN verification did not leave its input screen: \(app.debugDescription)")
            return
        }
        XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10),
            "PIN verification must dismiss its keyboard before another flow starts: \(app.debugDescription)")
    }
}

private extension String {
    var identifierSegment: String {
        map { $0.isLetter || $0.isNumber ? String($0) : "_" }.joined()
    }
}
