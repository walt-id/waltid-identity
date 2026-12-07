import XCTest
@testable import WalletSDK

final class RegistrationTrustConfigurationTests: XCTestCase {
    func testRegistrationTrustIsSeparateFromAccessTrust() {
        let defaults = WalletClientIDTrustConfiguration()
        XCTAssertTrue(defaults.registrationTrustAnchorsPEM.isEmpty)
        XCTAssertTrue(defaults.registrationSubjects.isEmpty)

        let configured = WalletClientIDTrustConfiguration(
            x509TrustAnchorsPEM: ["access-ca"],
            registrationTrustAnchorsPEM: ["registrar-ca"],
            registrationSubjects: ["verifier": "registered-party"]
        )
        XCTAssertEqual(configured.x509TrustAnchorsPEM, ["access-ca"])
        XCTAssertEqual(configured.registrationTrustAnchorsPEM, ["registrar-ca"])
        XCTAssertEqual(configured.registrationSubjects["verifier"], "registered-party")
    }
}
