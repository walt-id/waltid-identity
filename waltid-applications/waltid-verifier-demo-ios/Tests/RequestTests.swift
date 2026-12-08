import CryptoKit
import XCTest
@testable import VerifierDemo

final class RequestTests: XCTestCase {
    func testMinimalAgeRequest() throws {
        let fields = try Request().document().elements
        XCTAssertEqual(fields.map(\.name), ["age_over_18"])
        XCTAssertTrue(fields[0].required)
        XCTAssertFalse(fields[0].intentToRetain)
    }

    func testConflictingDuplicateFailsBeforeScanning() {
        var request = Request()
        request.fields.append(Field(name: " age_over_18 ", required: false))
        XCTAssertThrowsError(try request.document())
    }

    func testDocumentsKeepSeparateFieldsAndRejectDuplicateTypes() throws {
        let extra = Request(type: " example.other ", fields: [Field(namespace: "other", name: "flag", retain: true)])
        let result = try documents([Request(), extra])
        XCTAssertEqual(result.map(\.docType), ["org.iso.18013.5.1.mDL", "example.other"])
        XCTAssertTrue(result[1].elements[0].intentToRetain)
        XCTAssertThrowsError(try documents([Request(), .licence]))
    }

    func testComposeSigningHelperMatchesTheDisplayedPublicKey() throws {
        let key = try P256.Signing.PublicKey(pemRepresentation: DemoReaderKey.publicPEM())
        let message = Data("synthetic reader payload".utf8)
        let signature = try P256.Signing.ECDSASignature(rawRepresentation: DemoReaderKey.sign(message))
        XCTAssertTrue(key.isValidSignature(signature, for: message))
        XCTAssertFalse(key.isValidSignature(signature, for: Data()))
    }

    func testCertificateOrderAndMalformedSuffix() throws {
        func pem(_ body: String) -> String { "-----BEGIN CERTIFICATE-----\n\(body)\n-----END CERTIFICATE-----" }
        XCTAssertEqual(try certificates(pem("AQ==") + pem("Ag==")), [Data([1]), Data([2])])
        XCTAssertThrowsError(try certificates(pem("AQ==") + "bad"))
    }
}
