import XCTest

final class SharingUITests: XCTestCase {
    @MainActor func testExtensionReopensForegroundIdentityAndGrant() throws {
        let app = XCUIApplication()
        app.launch()
        app.buttons["Share"].tap()
        let action = app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Wallet storage check")).firstMatch
        if !action.waitForExistence(timeout: 6) { app.swipeUp() }
        XCTAssertTrue(action.waitForExistence(timeout: 10), app.debugDescription)
        action.tap()
        XCTAssertTrue(app.staticTexts["Sharing checked"].waitForExistence(timeout: 20), app.debugDescription)
    }
}
