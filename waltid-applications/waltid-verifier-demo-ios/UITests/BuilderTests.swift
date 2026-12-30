import XCTest

final class BuilderTests: XCTestCase {
    @MainActor
    func testHomeSelectsOnePresetAndKeepsConfigurationInSettings() {
        let app = XCUIApplication()
        app.launch()
        let age = app.buttons["Age 18+"]
        XCTAssertTrue(age.waitForExistence(timeout: 10))
        XCTAssertTrue(age.isSelected)
        XCTAssertTrue(app.buttons["Scan wallet QR"].isEnabled)
        XCTAssertTrue(app.buttons["Tap wallet with NFC"].isEnabled)
        XCTAssertFalse(app.switches["verifier.bundledTrust"].firstMatch.exists)

        let titles = ["Driving licence", "EU PID", "Age 18+"]
        for title in titles {
            app.buttons[title].tap()
            XCTAssertTrue(app.buttons[title].isSelected)
            for other in titles where other != title {
                XCTAssertFalse(app.buttons[other].isSelected, "\(other) remained selected after choosing \(title)")
            }
        }

        app.buttons["verifier.settings"].tap()
        let trust = app.switches["verifier.bundledTrust"].firstMatch
        XCTAssertTrue(trust.waitForExistence(timeout: 3))
        XCTAssertEqual(trust.value as? String, "1")
        trust.coordinate(withNormalizedOffset: CGVector(dx: 0.93, dy: 0.5)).tap()
        XCTAssertEqual(trust.value as? String, "0")
        let editor = app.buttons["Advanced request"]
        if !editor.isHittable { app.swipeUp() }
        let channel = app.switches["verifier.preferL2cap"].firstMatch
        XCTAssertTrue(channel.waitForExistence(timeout: 3))
        XCTAssertEqual(channel.value as? String, "1")
        channel.coordinate(withNormalizedOffset: CGVector(dx: 0.93, dy: 0.5)).tap()
        XCTAssertEqual(channel.value as? String, "0")
        editor.tap()
        XCTAssertTrue(app.navigationBars["Advanced request"].waitForExistence(timeout: 3))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        // Settings keeps its scroll position and removes rows that are off screen.
        XCTAssertTrue(app.navigationBars["Settings"].waitForExistence(timeout: 3))
        if !trust.exists { app.swipeDown() }
        XCTAssertTrue(trust.waitForExistence(timeout: 3))
        XCTAssertEqual(trust.value as? String, "0")

        let expected = ["certificateProfile": "1", "documentValidity": "1", "issuerJurisdiction": "1", "credentialStatus": "0"]
        for (policy, value) in expected {
            let toggle = app.switches["verifier.policy.\(policy)"].firstMatch
            for _ in 0..<3 where !toggle.exists { app.swipeUp() }
            XCTAssertTrue(toggle.exists, policy)
            XCTAssertEqual(toggle.value as? String, value, policy)
        }
    }
}
