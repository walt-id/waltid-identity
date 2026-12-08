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
        editor.tap()
        XCTAssertTrue(app.navigationBars["Advanced request"].waitForExistence(timeout: 3))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertEqual(trust.value as? String, "0")
    }
}
