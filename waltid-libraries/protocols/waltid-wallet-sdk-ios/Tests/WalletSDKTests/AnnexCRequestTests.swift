#if canImport(IdentityDocumentServices)
import IdentityDocumentServices
import WalletSDK
import XCTest

final class AnnexCRequestTests: XCTestCase {
    func testAppleRequirementsAndRetentionReachTheReviewWithoutFlatteningAlternatives() throws {
        guard #available(iOS 26.0, macOS 26.0, *) else { throw XCTSkip("Requires IdentityDocumentServices") }
        typealias Request = ISO18013MobileDocumentRequest
        let first = Request.DocumentRequest(documentType: "first", namespaces: [
            "ns": ["name": .init(isRetaining: true), "age": .init(isRetaining: false)]
        ])
        let second = Request.DocumentRequest(documentType: "second", namespaces: ["ns": ["name": .init(isRetaining: false)]])
        func parse(_ groups: [Request.PresentmentRequest]) throws -> AnnexCParsedRequest {
            try AnnexCParsedRequest(Request(presentmentRequests: groups, requestAuthentications: []))
        }
        let pair = Request.DocumentRequestSet(requests: [first, second])
        let optional = Request.DocumentRequestSet(requests: [second])
        let parsed = try parse([
            .init(documentRequestSets: [pair], isMandatory: true),
            .init(documentRequestSets: [optional], isMandatory: false)
        ])
        XCTAssertEqual(parsed.documents.map(\.documentType), ["first", "second", "second"])
        XCTAssertEqual(parsed.documents.map(\.mandatory), [true, true, false])
        XCTAssertEqual(parsed.documents.first?.intentToRetain, ["ns": ["name": true, "age": false]])
        XCTAssertTrue(parsed.readerCertificateChains.isEmpty)
        XCTAssertThrowsError(try parse([]))
        XCTAssertThrowsError(try parse([.init(documentRequestSets: [pair, optional], isMandatory: true)]))
        XCTAssertThrowsError(try parse([.init(documentRequestSets: [pair], isMandatory: false)]))
        // Older SDKs cannot expose this field. The wallet also rejects the constraint in the raw request.
        #if compiler(>=6.4)
        if #available(iOS 27.0, macOS 27.0, *) {
            var restricted = first
            restricted.issuerKeyIdentifiers = [Data([1])]
            XCTAssertThrowsError(try parse([.init(documentRequestSets: [.init(requests: [restricted])], isMandatory: true)]))
        }
        #endif
    }
}
#endif
