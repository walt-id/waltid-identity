#if canImport(WalletCore) && os(iOS)
import XCTest
@preconcurrency import WalletCore
@testable import WalletSDK

#if WALLET_SDK_BRIDGE_FIXTURES
final class KMPProximitySessionBridgeTests: XCTestCase {
    func testSwiftRejectionSurvivesKotlinCallbackAndRetainsValidReasons() async throws {
        struct Reject: WalletSDK.ProximityApplicationProfile {
            let id = "test-v1"
            let reason: String
            func evaluate(_ input: WalletSDK.ProximityApplicationProfileInput) async throws -> WalletSDK.ProximityApplicationProfileResult {
                .rejected(reason: reason)
            }
        }
        let core = WalletCore.ProximityBridgeTestSession()
        for reason in ["", "  \n", "\u{1c}", "Outside this profile"] {
            let configuration = try WalletSDK.ProximityConfiguration(applicationProfiles: [Reject(reason: reason)])
            let rejection = try await core.rejection(configuration: configuration.toKMPConfiguration())
            XCTAssertEqual(rejection, reason == "Outside this profile" ? reason : "The application profile rejected this request.")
        }
    }

    func testRealBridgeStreamsReviewAndForwardsEverySelectedField() async throws {
        let fields = ["given_name", "family_name"]
        let core = WalletCore.ProximityBridgeTestSession()
        let bridge = KMPProximityPresentationSessionBridge(session: core.session, nfcHost: IOSNfcHostPlatformAdapter())
        let session = WalletSDK.ProximitySession(bridge: bridge)
        var iterator = session.states.makeAsyncIterator()
        guard case let .reviewRequired(projected, _) = await iterator.next() else {
            return XCTFail("The real KMP bridge did not publish review")
        }
        XCTAssertEqual(projected.documents[0].credentialOptions[0].requestedElements.map(\.elementIdentifier), fields)
        let selected: Set<WalletSDK.ProximityElementReference> = Set(try fields.map {
            try .init(namespace: "org.iso.18013.5.1", elementIdentifier: $0)
        })
        let result = try await session.dispatch(.approve(reviewID: projected.reviewID, submission: .init(documents: [
            .init(requestIndex: 0, credentialID: "credential-1", disclosedElements: selected)
        ])))
        XCTAssertEqual(result, .accepted)
        let forwarded = try XCTUnwrap(core.lastApproval)
        XCTAssertEqual(forwarded.reviewId.value, projected.reviewID.value)
        XCTAssertEqual(forwarded.submission.documents.count, 1)
        XCTAssertEqual(try forwarded.submission.toSwiftSubmission().documents[0].disclosedElements, selected)
        let nextState1 = await iterator.next()
        XCTAssertEqual(nextState1, .sendingResponse(exchange: 1))
        let beforeCompletion = Date()
        core.completeResponse()
        let nextState2 = await iterator.next()
        guard case let .completed(exchanges, declined, receipt) = nextState2 else {
            return XCTFail("The real receipt did not cross the bridge")
        }
        XCTAssertEqual(exchanges, 1)
        XCTAssertFalse(declined)
        let actualReceipt = try XCTUnwrap(receipt)
        XCTAssertEqual(try session.delivery.receipts, [actualReceipt])
        XCTAssertNil(try session.delivery.unconfirmedExchange)
        XCTAssertEqual(actualReceipt.review, projected)
        XCTAssertEqual(actualReceipt.submission.documents[0].disclosedElements, selected)
        XCTAssertEqual(actualReceipt.approvalTiming, .duringConnection)
        XCTAssertGreaterThanOrEqual(actualReceipt.completedAt, beforeCompletion.addingTimeInterval(-1))
        XCTAssertLessThanOrEqual(actualReceipt.completedAt, Date().addingTimeInterval(1))
        let nextState3 = await iterator.next()
        XCTAssertNil(nextState3)
        await session.close()
        XCTAssertEqual(core.closeCalls, 1)
    }

    func testRealBridgeCancellationRemovesReviewAndStopsLaterStates() async throws {
        let core = WalletCore.ProximityBridgeTestSession()
        let bridge = KMPProximityPresentationSessionBridge(session: core.session, nfcHost: IOSNfcHostPlatformAdapter())
        let session = WalletSDK.ProximitySession(bridge: bridge)
        var iterator = session.states.makeAsyncIterator()
        guard case let .reviewRequired(review, reason) = await iterator.next() else {
            return XCTFail("Missing projected review")
        }
        XCTAssertEqual(reason, .preparedSharingChanged)
        XCTAssertTrue(review.documents[0].requiredElements.isEmpty)
        XCTAssertTrue(review.readerAuthentication.isEmpty)
        XCTAssertTrue(review.useCases.isEmpty)
        XCTAssertTrue(review.applicationAuthorizations.isEmpty)
        let result = try await session.dispatch(.cancel)
        XCTAssertEqual(result, .accepted)
        let nextState4 = await iterator.next()
        XCTAssertEqual(nextState4, .cancelled)
        core.publishLateReview()
        let nextState5 = await iterator.next()
        XCTAssertNil(nextState5)
        XCTAssertEqual(core.cancelCalls, 1)
        await session.close()
    }
}
#endif

final class KMPProximityProjectionTests: XCTestCase {
    func testReaderProjectionKeepsScopeAndAuthoritySeparateFromIdentity() throws {
        func statement(_ index: Int32, trusted: Bool) throws -> WalletSDK.ProximityReaderAuthentication {
            let trust = WalletCore.ProximityReaderTrustDecision(
                state: trusted ? .trusted : .validButUntrusted, certificatePath: .valid,
                revocation: .notChecked, rical: .matched, displayName: "Same name",
                reason: nil, authorityName: "Shared authority"
            )
            return try WalletCore.ProximityReaderAuthentication(
                scope: WalletCore.ProximityReaderAuthenticationScopeWholeRequest.shared,
                outcome: WalletCore.ProximityReaderAuthenticationOutcomeValid(trust: trust),
                authenticationIndex: index, readerIndex: KotlinInt(int: index)
            ).toSwiftAuthentication()
        }
        let trusted = try statement(0, trusted: true)
        let untrusted = try statement(1, trusted: false)
        XCTAssertEqual(trusted.scope, .wholeRequest)
        XCTAssertEqual(trusted.displayName, "Same name")
        XCTAssertNil(untrusted.displayName)
        XCTAssertEqual([trusted.authorityName, untrusted.authorityName], ["Shared authority", "Shared authority"])
        XCTAssertEqual([trusted.readerIndex, untrusted.readerIndex], [0, 1])
    }

    func testUnsatisfiedRequestProjectionPreservesDocumentIndicesNamespacesAndRetention() throws {
        let summary = WalletCore.ProximityUnsatisfiedRequest(documents: [
            WalletCore.ProximityUnsatisfiedDocument(requestIndex: 0, docType: "photo.id", requestedElements: [
                WalletCore.ProximityRequestedElement(namespace: "first.namespace", elementIdentifier: "portrait", intentToRetain: true, satisfiesRequestedElements: []),
            ]),
            WalletCore.ProximityUnsatisfiedDocument(requestIndex: 1, docType: "photo.id", requestedElements: [
                WalletCore.ProximityRequestedElement(namespace: "second.namespace", elementIdentifier: "名", intentToRetain: false, satisfiesRequestedElements: []),
            ]),
        ])
        let state = try WalletCore.ProximityStateNoData(exchange: 2, unsatisfiedRequest: summary).toSwiftState()
        guard case let .noData(exchange, request) = state else { return XCTFail("Missing no-data state") }
        XCTAssertEqual(exchange, 2)
        XCTAssertTrue(state.legalActions.isEmpty)
        let projected = request
        XCTAssertEqual(projected.documents.map(\.requestIndex), [0, 1])
        XCTAssertEqual(projected.documents.map(\.documentType), ["photo.id", "photo.id"])
        XCTAssertEqual(projected.documents.flatMap { $0.requestedElements.map(\.namespace) }, ["first.namespace", "second.namespace"])
        XCTAssertEqual(projected.documents.flatMap { $0.requestedElements.map(\.elementIdentifier) }, ["portrait", "名"])
        XCTAssertEqual(projected.documents.flatMap { $0.requestedElements.map(\.intentToRetain) }, [true, false])
    }

    func testNoDataProjectionPreservesKotlinAcceptedDocumentTypes() throws {
        for documentType in ["\u{200B}", "\u{0085}", " \u{200B}\t", "org.example.\u{200B}"] {
            let summary = WalletCore.ProximityUnsatisfiedRequest(documents: [
                WalletCore.ProximityUnsatisfiedDocument(requestIndex: 0, docType: documentType, requestedElements: [
                    WalletCore.ProximityRequestedElement(namespace: "namespace", elementIdentifier: "name", intentToRetain: false, satisfiesRequestedElements: []),
                ]),
            ])
            let state = try WalletCore.ProximityStateNoData(exchange: 2, unsatisfiedRequest: summary).toSwiftState()
            guard case let .noData(exchange, request) = state else { return XCTFail("Missing no-data state") }
            XCTAssertEqual(exchange, 2)
            XCTAssertEqual(request.documents.first?.documentType, documentType)
            XCTAssertTrue(state.legalActions.isEmpty)
        }
    }

    func testReaderCAImportUsesSuppliedDateForValidity() async throws {
        // Public WAL-1349 test CA, valid from 2026-09-01 to 2036-08-29.
        let certificate = try XCTUnwrap(Data(base64Encoded: Self.readerCaDerBase64))
        let settings = WalletSDK.ProximityReaderTrustSettings(readerPolicy: .requireTrusted)
        let validFrom = try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-09-01T08:15:22Z"))
        let validUntil = try XCTUnwrap(ISO8601DateFormatter().date(from: "2036-08-29T08:15:22Z"))

        for date in [validFrom, validFrom.addingTimeInterval(0.25), validUntil] {
            let preview = try await WalletSDK.ProximityReaderTrustSettingsCodec.prepareImport(
                sourceName: "reader-ca.der", data: certificate, existing: settings, now: date
            )
            XCTAssertEqual(preview.readerAuthorities.count, 1)
            XCTAssertEqual(preview.readerAuthorities.first?.validFrom, validFrom)
            XCTAssertEqual(preview.readerAuthorities.first?.validUntil, validUntil)
            XCTAssertEqual(preview.resultingSettings.readerPolicy, .requireTrusted)
            XCTAssertEqual(preview.resultingSettings.trustAnchors.count, 1)
            XCTAssertTrue(settings.trustAnchors.isEmpty)
        }

        for date in [validFrom.addingTimeInterval(-0.25), validUntil.addingTimeInterval(0.25)] {
            do {
                _ = try await WalletSDK.ProximityReaderTrustSettingsCodec.prepareImport(
                    sourceName: "reader-ca.der", data: certificate, existing: settings, now: date
                )
                XCTFail("Import accepted a certificate outside its validity period")
            } catch {
                XCTAssertTrue(error.localizedDescription.contains(
                    date < validFrom ? "not yet valid" : "expired"
                ), "Unexpected import error: \(error)")
            }
        }
    }

    private static let readerCaDerBase64 =
        "MIIB5jCCAYygAwIBAgIIQAAAAAAAAAIwCgYIKoZIzj0EAwIwKDEmMCQGA1UEAwwdV0FMLTEzNDkgTG9jYWwgUmVhZGVyIFRlc3QgQ0EwHhcNMjYwOTAxMDgxNTIyWhcNMzYwODI5MDgxNTIyWjAoMSYwJAYDVQQDDB1XQUwtMTM0OSBMb2NhbCBSZWFkZXIgVGVzdCBDQTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABLkoxDaSw3orgCt+rU6tkUzMqbvwbGSW79yUDGFF7/RACZJuY33ELFPTTZnx6vYGuVFZ4DiMI8a7YfPwQRY4mVajgZ8wgZwwEgYDVR0TAQH/BAgwBgEB/wIBADAOBgNVHQ8BAf8EBAMCAQYwHQYDVR0OBBYEFI7/672ZcKzVj4pzE9lFgmc6kpFvMFcGA1UdIwRQME6AFI7/672ZcKzVj4pzE9lFgmc6kpFvoSykKjAoMSYwJAYDVQQDDB1XQUwtMTM0OSBMb2NhbCBSZWFkZXIgVGVzdCBDQYIIQAAAAAAAAAIwCgYIKoZIzj0EAwIDSAAwRQIhAKrZrpvBEYeWpezCh6b48gvPzaHLXUbGfmOApayRI9MVAiBds/mL9fhhsBWtlFj2LSaMGsuPYVVIbT2d3YeWSVrJxg=="

    func testFailedStatePreservesCodeRecoveryAndHasNoLegalActions() throws {
        let error = WalletCore.ProximityError(category: .transport, code: "peer_disconnected",
            message: "Reader disconnected", recovery: .startNewSession)
        let projected = try WalletCore.ProximityStateFailed(error: error).toSwiftState()
        XCTAssertEqual(projected, .failed(.init(category: .transport, code: "peer_disconnected",
            message: "Reader disconnected", recovery: .startNewSession)))
        XCTAssertTrue(projected.legalActions.isEmpty)
    }

    func testSubmissionProjectionPreservesEveryApprovedField() throws {
        let fields: Set<WalletCore.ProximityElementReference> = [
            .init(namespace: "org.iso.18013.5.1", elementIdentifier: "age_over_18"),
            .init(namespace: "org.iso.18013.5.1", elementIdentifier: "portrait"),
        ]
        for continueAfterResponse in [false, true] {
            let submission = WalletCore.ProximitySubmission(documents: [
                .init(requestIndex: 0, credentialId: "credential-1", disclosedElements: fields),
                .init(requestIndex: 1, credentialId: "credential-2", disclosedElements: fields),
            ], continueAfterResponse: continueAfterResponse)

            let projected = try submission.toSwiftSubmission()

            XCTAssertEqual(projected.continueAfterResponse, continueAfterResponse)
            XCTAssertEqual(projected.documents.map(\.requestIndex), [0, 1])
            XCTAssertEqual(projected.documents.map(\.credentialID), ["credential-1", "credential-2"])
            for document in projected.documents {
                XCTAssertEqual(document.disclosedElements, [
                    try .init(namespace: "org.iso.18013.5.1", elementIdentifier: "age_over_18"),
                    try .init(namespace: "org.iso.18013.5.1", elementIdentifier: "portrait"),
                ])
            }
        }
    }

    func testReviewProjectionPreservesRequiredFieldsAndAllowsNone() throws {
        let portrait = WalletCore.ProximityElementReference(
            namespace: "org.iso.18013.5.1", elementIdentifier: "portrait"
        )
        let option = WalletCore.ProximityCredentialOption(
            credentialId: "credential-1", label: "Identity", issuer: nil,
            validUntil: KotlinInstant.companion.fromEpochSeconds(epochSeconds: 2_000_000_000, nanosecondAdjustment: Int32(0)),
            deviceAuthentication: .signature,
            requestedElements: [.init(namespace: portrait.namespace, elementIdentifier: portrait.elementIdentifier,
                                      intentToRetain: false, satisfiesRequestedElements: [])]
        )
        for requiredFields: Set<WalletCore.ProximityElementReference> in [[], [portrait]] {
            let review = WalletCore.ProximityDocumentReview(
                requestIndex: 0, docType: "org.iso.18013.5.1.mDL",
                credentialOptions: [option], requiredElements: requiredFields
            )

            let projected = try review.toSwiftReview()

            let expected: Set<WalletSDK.ProximityElementReference> = requiredFields.isEmpty ? [] : [
                try .init(namespace: portrait.namespace, elementIdentifier: portrait.elementIdentifier),
            ]
            XCTAssertEqual(projected.requiredElements, expected)
            XCTAssertEqual(projected.credentialOptions.count, 1)
        }
    }
}

#endif
