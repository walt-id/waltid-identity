import XCTest

final class BuilderTests: XCTestCase {
    @MainActor
    func testSwitchingToMinimalRequestRemovesLicenceFields() {
        let app = XCUIApplication()
        app.launch()
        let licence = app.buttons["Driving licence"]
        XCTAssertTrue(licence.waitForExistence(timeout: 10))
        licence.tap()
        let names = app.staticTexts["given_name, family_name, portrait"]
        XCTAssertTrue(names.waitForExistence(timeout: 2))
        app.buttons["EU PID"].tap()
        XCTAssertTrue(app.staticTexts["eu.europa.ec.eudi.pid.1"].waitForExistence(timeout: 2))
        XCTAssertTrue(app.staticTexts["given_name, family_name"].exists)
        app.buttons["Age 18+"].tap()
        XCTAssertTrue(app.staticTexts["age_over_18"].waitForExistence(timeout: 2))
        XCTAssertFalse(names.exists)
    }
}
