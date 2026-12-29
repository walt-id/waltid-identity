import XCTest

// Start immediately. The deadline limits new queries, not an accessibility snapshot
// already in flight. XCTest can take several seconds to return a single snapshot.
@MainActor
func waitForWalletAccessibility(timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
    let deadline = ProcessInfo.processInfo.systemUptime + timeout
    repeat {
        if condition() { return true }
        let remaining = deadline - ProcessInfo.processInfo.systemUptime
        guard remaining > 0 else { return false }
        RunLoop.current.run(until: Date(timeIntervalSinceNow: min(0.2, remaining)))
    } while ProcessInfo.processInfo.systemUptime < deadline
    return false
}

@MainActor
func waitForPreparedWallet(_ app: XCUIApplication, timeout: TimeInterval) -> String? {
    // These controls are rendered after the initial credential read. A whole-app snapshot
    // can stall XCTest during the transition from signing-key setup to Home.
    let prepared = app.descendants(matching: .any).matching(NSPredicate(
        format: "identifier == %@ OR identifier BEGINSWITH %@",
        "wallet.credentials.empty", "wallet.credentialCard."
    )).firstMatch
    let failure = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "Bootstrap failed")).firstMatch
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if prepared.exists { return "Wallet ready" }
        if failure.exists { return failure.label }
        RunLoop.current.run(until: Date().addingTimeInterval(0.4))
    }
    return nil
}

/// First-use mdoc registration is an expected system step, separate from wallet receipt rendering.
@MainActor
func allowIdentityDocumentRegistrationIfRequested(file: StaticString = #filePath, line: UInt = #line) {
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    // iOS 27 reports this container as both Alert and Sheet. Match its text without binding a type.
    let prompt = springboard.descendants(matching: .any)
        .matching(NSPredicate(format: "label CONTAINS %@", "Identity Verification")).firstMatch
    guard prompt.waitForExistence(timeout: 15) else { return }
    let allow = springboard.buttons["Allow"]
    let ready = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
        prompt.exists && allow.exists && allow.isEnabled && allow.isHittable
    }, object: nil)
    guard XCTWaiter.wait(for: [ready], timeout: 5) == .completed else {
        XCTFail("Identity verification consent has no hittable Allow button: \(springboard.debugDescription)",
                file: file, line: line)
        return
    }
    // SpringBoard can ignore the first tap even after reporting a hittable button. Retry only this
    // consent's Allow action once, and require dismissal within the same ten-second wait budget.
    for _ in 0..<2 {
        guard prompt.exists else { return }
        if allow.exists && allow.isEnabled && allow.isHittable {
            allow.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
        if prompt.waitForNonExistence(timeout: 5) { return }
    }
    XCTFail("Identity verification consent did not close: \(springboard.debugDescription)",
            file: file, line: line)
}

/// Wait for usable Home after receiving or sharing, without racing the five-second result sheet.
@MainActor
func waitForIdleResultDismissal(_ app: XCUIApplication, timeout: TimeInterval = 20,
                                file: StaticString = #filePath, line: UInt = #line) {
    // Poll one accessibility property; assert receipt dismissal once Home is usable.
    XCTAssertTrue(app.buttons["wallet.scanButton"].wait(for: \.isHittable, toEqual: true, timeout: timeout),
                  app.debugDescription, file: file, line: line)
    XCTAssertFalse(app.buttons["issuance-done"].exists, file: file, line: line)
    XCTAssertFalse(app.buttons["wallet.presentationDone"].exists, file: file, line: line)
}

/// A previous card can appear before the new one. Wait for the complete list before comparing IDs.
@MainActor
func walletCardIDs(_ app: XCUIApplication, expectedCount: Int, timeout: TimeInterval = 20,
                   file: StaticString = #filePath, line: UInt = #line) -> Set<String> {
    let cards = app.descendants(matching: .any)
        .matching(NSPredicate(format: "identifier BEGINSWITH %@", "wallet.credentialCard."))
    let ready = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
        Set(cards.allElementsBoundByIndex.map(\.identifier)).count == expectedCount
    }, object: nil)
    XCTAssertEqual(XCTWaiter.wait(for: [ready], timeout: timeout), .completed,
                   "Expected \(expectedCount) distinct credential cards", file: file, line: line)
    let ids = Set(cards.allElementsBoundByIndex.map(\.identifier))
    XCTAssertEqual(ids.count, expectedCount, file: file, line: line)
    return ids
}
