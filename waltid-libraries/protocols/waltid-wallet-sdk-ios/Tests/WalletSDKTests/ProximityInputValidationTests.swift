import XCTest
@testable import WalletSDK

final class ProximityInputValidationTests: XCTestCase {
    func testHostSuppliedHandlesAnchorsAndProviderResultsFailRecoverably() {
        XCTAssertThrowsError(try PresentationPreviewHandle(value: " \n"))
        XCTAssertThrowsError(try ProximityReaderTrustAnchor(certificateDER: Data()))
        XCTAssertThrowsError(try ProximityRICALProviderResult.available(signedRICAL: Data()))
        XCTAssertThrowsError(try ProximityCertificateRevocationResult.indeterminate(reason: " "))
    }

    func testUnsatisfiedRequestRejectsInvalidDisplayContext() throws {
        let field = ProximityRequestedElement(namespace: "namespace", elementIdentifier: "name", intentToRetain: false, satisfiesRequestedElements: [])
        assertInvalid { try ProximityUnsatisfiedRequest(documents: []) }
        assertInvalid { try ProximityUnsatisfiedDocument(requestIndex: -1, documentType: "document", requestedElements: [field]) }
        assertInvalid { try ProximityUnsatisfiedDocument(requestIndex: 0, documentType: " ", requestedElements: [field]) }
        assertInvalid { try ProximityUnsatisfiedDocument(requestIndex: 0, documentType: "document", requestedElements: []) }
        let summary = try ProximityUnsatisfiedRequest(documents: [.init(requestIndex: 0, documentType: "document", requestedElements: [field])])
        XCTAssertEqual(summary.documents.first?.requestedElements, [field])
        XCTAssertEqual(ProximityState.noData(exchange: 1, unsatisfiedRequest: summary).legalActions, [])
    }

    func testUnsatisfiedDocumentTypeUsesKotlinBlankValidation() throws {
        let field = ProximityRequestedElement(namespace: "namespace", elementIdentifier: "name", intentToRetain: false, satisfiesRequestedElements: [])
        // Kotlin treats format characters and NEXT LINE as nonblank; preserve the original value.
        for documentType in ["\u{200B}", "\u{0085}", " \u{200B}\t", "org.example.\u{200B}"] {
            let document = try ProximityUnsatisfiedDocument(requestIndex: 0, documentType: documentType, requestedElements: [field])
            XCTAssertEqual(document.documentType, documentType)
        }
        // Kotlin whitespace includes separator categories and these control characters.
        for documentType in ["", " \t\n", "\u{001C}", "\u{001F}", "\u{00A0}", "\u{2007}", "\u{2028}", "\u{2029}", "\u{202F}", "\u{3000}"] {
            assertInvalid { try ProximityUnsatisfiedDocument(requestIndex: 0, documentType: documentType, requestedElements: [field]) }
        }
    }

    func testProfileRegistrationCapturesOneValidatedIdentifier() throws {
        final class Profile: ProximityApplicationProfile, @unchecked Sendable {
            var id = "registered-v1"
            func evaluate(_ input: ProximityApplicationProfileInput) async throws -> ProximityApplicationProfileResult {
                .notRecognized
            }
        }
        let profile = Profile()
        assertInvalid { try ProximityConfiguration(applicationProfiles: [profile, profile]) }
        let configuration = try ProximityConfiguration(applicationProfiles: [profile])
        profile.id = "\u{1c}"
        XCTAssertEqual(configuration.applicationProfiles.map(\.id), ["registered-v1"])
        assertInvalid { try ProximityConfiguration(applicationProfiles: [profile]) }
    }

    func testConfigurationRejectsInvalidLimitsAndProfilePolicyRecoverably() throws {
        for limit in [Int.min, 0, 16_777_217, Int.max] {
            assertInvalid { try ProximityConfiguration(maximumMessageBytes: limit) }
        }
        for limit in [1, 16_777_216] {
            XCTAssertEqual(try ProximityConfiguration(maximumMessageBytes: limit).maximumMessageBytes, limit)
        }
        XCTAssertEqual(try ProximityConfiguration(profile: .eudiARF3FCAF202608).readerPolicy, .requireTrusted)
        assertInvalid { try ProximityConfiguration(profile: .eudiARF3FCAF202608, readerPolicy: .allowAnonymousOrUntrusted) }
        XCTAssertEqual(try ProximityConfiguration(profile: .eudiARF3FCAF202608,
            readerPolicy: .requireTrusted).readerPolicy, .requireTrusted)
        XCTAssertEqual(ProximityConfiguration().maximumMessageBytes, 1_048_576)
    }

    func testTrustDecisionRejectsIncoherentEvidenceWithoutGrantingTrust() throws {
        assertInvalid { try ProximityReaderTrustDecision(state: .notEvaluated) }
        assertInvalid { try ProximityReaderTrustDecision(state: .trusted) }
        assertInvalid { try ProximityReaderTrustDecision(state: .revoked) }
        assertInvalid { try ProximityReaderTrustDecision(state: .validButUntrusted, revocation: .revoked) }
        assertInvalid { try ProximityReaderTrustDecision(state: .trusted, certificatePath: .valid,
            revocation: .indeterminate) }
        assertInvalid { try ProximityReaderTrustDecision(state: .validButUntrusted, displayName: " \n") }
        XCTAssertEqual(try ProximityReaderTrustDecision(state: .trusted,
            certificatePath: .valid).state, .trusted)
    }

    func testProfileAuthorizationRejectsIncompleteOrUnboundHostResults() throws {
        assertInvalid { try ProximityApplicationAuthorizationDetail(id: "", label: "Label", value: "Value") }
        let detail = try ProximityApplicationAuthorizationDetail(id: "amount", label: "Amount", value: "10")
        let digest = Data(repeating: 0, count: 32)
        assertInvalid { try ProximityApplicationAuthorization(profileID: "profile", displayTitle: "Title",
            details: [], compatibleCredentialIDs: ["credential"], resultBindingDigest: digest) }
        assertInvalid { try ProximityApplicationAuthorization(profileID: "profile", displayTitle: "Title",
            details: [detail, detail], compatibleCredentialIDs: ["credential"], resultBindingDigest: digest) }
        assertInvalid { try ProximityApplicationAuthorization(profileID: "profile", displayTitle: "Title",
            details: [detail], compatibleCredentialIDs: ["credential"], resultBindingDigest: Data()) }
        let foreign = try ProximityDeviceSignedElement(credentialID: "other", namespace: "ns",
            elementIdentifier: "amount", valueCBOR: Data([0x01]))
        assertInvalid { try ProximityApplicationAuthorization(
            profileID: "profile",
            displayTitle: "Title",
            details: [detail],
            compatibleCredentialIDs: ["credential"],
            resultBindingDigest: digest,
            deviceSignedElements: [foreign]
        ) }
        let valid = try ProximityApplicationAuthorization(profileID: "profile", displayTitle: "Title",
            details: [detail], compatibleCredentialIDs: ["credential"], resultBindingDigest: digest)
        XCTAssertEqual(valid.resultBindingDigest, digest)
    }

    func testDisclosureRejectsEmptyAndDuplicateSelectionsRecoverably() throws {
        assertInvalid { try ProximityElementReference(namespace: "", elementIdentifier: "name") }
        let element = try ProximityElementReference(namespace: "ns", elementIdentifier: "name")
        assertInvalid { try ProximityDocumentSubmission(requestIndex: -1, credentialID: "id", disclosedElements: [element]) }
        assertInvalid { try ProximityDocumentSubmission(requestIndex: Int(Int32.max) + 1, credentialID: "id", disclosedElements: [element]) }
        XCTAssertEqual(try ProximityDocumentSubmission(requestIndex: Int(Int32.max), credentialID: "id",
            disclosedElements: [element]).requestIndex, Int(Int32.max))
        assertInvalid { try ProximityDocumentSubmission(requestIndex: 0, credentialID: "id", disclosedElements: []) }
        assertInvalid { try ProximitySubmission(documents: []) }
        let document = try ProximityDocumentSubmission(requestIndex: 0, credentialID: "id", disclosedElements: [element])
        assertInvalid { try ProximitySubmission(documents: [document, document]) }
        XCTAssertEqual(try ProximitySubmission(documents: [document]).documents, [document])
    }

    func testStoredPolicyCannotDowngradeAProfileThatRequiresTrustedReaders() throws {
        let configuration = try ProximityConfiguration(profile: .eudiARF3FCAF202608, readerPolicy: .requireTrusted)
        assertInvalid { try ProximityReaderTrustSettings().applying(to: configuration) }
        assertInvalid { try ProximityReaderTrustSettings().applying(to: configuration, replaceReaderPolicy: true) }
        let strict = try ProximityConfiguration(readerPolicy: .requireTrusted)
        assertInvalid { try ProximityReaderTrustSettings().applying(to: strict) }
        XCTAssertEqual(try ProximityReaderTrustSettings().applying(to: strict, replaceReaderPolicy: true).readerPolicy,
                       .allowAnonymousOrUntrusted)
        XCTAssertEqual(try ProximityReaderTrustSettings(readerPolicy: .requireTrusted)
            .applying(to: configuration).readerPolicy, .requireTrusted)
    }

    private func assertInvalid<T>(_ operation: () throws -> T, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try operation(), file: file, line: line) { error in
            guard case WalletError.invalidInput = error else {
                return XCTFail("Expected recoverable invalid-input error, got \(error)", file: file, line: line)
            }
        }
    }
}
