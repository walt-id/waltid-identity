import XCTest
@testable import WalletSDK

final class RegistrationTrustConfigurationTests: XCTestCase {
    func testRegistrationTrustIsSeparateFromAccessTrust() {
        let defaults = WalletClientIDTrustConfiguration()
        XCTAssertTrue(defaults.registrationTrustAnchorsPEM.isEmpty)
        XCTAssertTrue(defaults.registrationSubjects.isEmpty)
        XCTAssertTrue(defaults.registrationStatusSignerCertificates.isEmpty)

        let configured = WalletClientIDTrustConfiguration(
            x509TrustAnchorsPEM: ["access-ca"],
            registrationTrustAnchorsPEM: ["registrar-ca"],
            registrationSubjects: ["verifier": "registered-party"],
            registrationStatusSignerCertificates: ["https://registrar.example/status": "status-signer"]
        )
        XCTAssertEqual(configured.x509TrustAnchorsPEM, ["access-ca"])
        XCTAssertEqual(configured.registrationTrustAnchorsPEM, ["registrar-ca"])
        XCTAssertEqual(configured.registrationSubjects["verifier"], "registered-party")
        XCTAssertEqual(configured.registrationStatusSignerCertificates["https://registrar.example/status"], "status-signer")
    }
}
