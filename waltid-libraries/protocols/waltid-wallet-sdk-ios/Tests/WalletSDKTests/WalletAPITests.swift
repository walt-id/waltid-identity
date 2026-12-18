import XCTest
@testable import WalletSDK

final class WalletAPITests: XCTestCase {
    func testMigrationBridgeRequiresOneStepWithItsMatchingHandle() throws {
        func decode(_ json: String) throws -> MigrationStepData {
            try JSONDecoder().decode(MigrationStepData.self, from: Data(json.utf8))
        }
        guard case .deferred(let continuation) = try decode(#"{"deferred":{"continuation":"deferred-id"}}"#),
              case .awaiting(let session) = try decode(#"{"awaiting":{"session":"session-id"}}"#) else {
            return XCTFail("Expected the retained issuance handles")
        }
        let blocked = #"{"unavailable":{"item":{"action":"RequestFromIssuer","credentialType":"PID","id":"p","reviewNumber":2},"canPostpone":true}}"#
        guard case .unavailable(let item, let allowed) = try decode(blocked) else { return XCTFail("Expected pending PID") }
        XCTAssertEqual(item.reviewNumber, 2)
        XCTAssertTrue(allowed)
        XCTAssertEqual(continuation.rawValue, "deferred-id")
        XCTAssertEqual(session.rawValue, "session-id")
        XCTAssertThrowsError(try decode(#"{"deferred":{"session":"session-id"}}"#))
        XCTAssertThrowsError(try decode(#"{"complete":{},"awaiting":{"session":"session-id"}}"#))
    }

    func testEmptyOfferFailsBeforeCrossingTheNativeBoundary() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        let offer = try XCTUnwrap(URLComponents().url)
        let request = IssuanceRequest(offer: offer)
        do {
            _ = try await wallet.startIssuance(request)
            XCTFail("Expected invalidInput")
        } catch WalletError.invalidInput { }
        XCTAssertTrue(bridge.issuanceRequests.isEmpty)
    }

    func testEffectiveReviewPreservesTypedPathsAndUsesOrdinarySubmission() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        let handle = try! PresentationPreviewHandle(value: "review-handle")
        let credentials: [PresentationCredentialSelection] = [.init(queryID: "q", credentialID: "credential")]
        let disclosures: [PresentationDisclosureSelection] = [.init(queryID: "q", credentialID: "credential", path: #""items".1"#)]
        bridge.effectiveReview = .init(credentials: [.init(queryID: "q", credentialID: "credential",
            format: "dc+sd-jwt", claimsJSON: #"{"items":[false]}"#, wholeCredential: false, locations: [
                .init(sourcePathJSON: #"["items",1]"#, receivedPathJSON: #"["items",0]"#,
                      sharedBy: [#""items".1"#], alwaysCarried: false)])])
        let review = try await wallet.reviewPresentation(
            previewHandle: handle,
            selection: .init(credentials: credentials, disclosures: disclosures),
            did: "did:example:holder"
        )
        XCTAssertEqual(review.claims, bridge.effectiveReview)
        XCTAssertEqual(bridge.effectiveReviewArguments?.0, handle)
        XCTAssertEqual(bridge.effectiveReviewArguments?.1, credentials)
        XCTAssertEqual(bridge.effectiveReviewArguments?.2, disclosures)
        XCTAssertEqual(bridge.effectiveReviewArguments?.3, "did:example:holder")
        _ = try await wallet.submitPresentation(review)
        XCTAssertEqual(bridge.submitCalls.last?.selectedCredentialOptions, credentials)
        let other = Wallet(bridge: bridge)
        do { _ = try await other.submitPresentation(review); XCTFail("A second wallet accepted this review") }
        catch let error as WalletError { XCTAssertEqual(error, .invalidInput("Review belongs to another wallet")) }
        bridge.error = .invalidInput("Stale review")
        do {
            _ = try await wallet.reviewPresentation(
                previewHandle: handle,
                selection: .init(credentials: credentials)
            )
            XCTFail("Expected typed error")
        } catch let error as WalletError { XCTAssertEqual(error, .invalidInput("Stale review")) }
    }

    func testStatusFacadeForwardsSelectionAndCloseAndPreservesStreamFailures() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        _ = try await wallet.refreshCredentialStatuses(ids: ["identity"], force: true)
        XCTAssertEqual(bridge.statusRefreshIDs, ["identity"])
        XCTAssertEqual(bridge.statusRefreshForce, true)
        bridge.statusUpdates = AsyncThrowingStream { $0.finish(throwing: WalletError.credentialStatusReviewChanged) }
        var updates = await wallet.credentialStatuses.makeAsyncIterator()
        do {
            _ = try await updates.next()
            XCTFail("A bridge failure must not become an empty clear snapshot")
        } catch let error as WalletError {
            XCTAssertEqual(error, .credentialStatusReviewChanged)
        }
        try await wallet.close()
        XCTAssertEqual(bridge.statusCloseCalls, 1)
    }

    func testTypedPaymentFailuresRemainActionableThroughFacade() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        bridge.error = .paymentConsent(.missingTranslation, message: "Payment instructions unavailable")
        do {
            _ = try await wallet.reviewPresentation(
                previewHandle: .init(value: "preview"),
                selection: .init(
                    credentials: [.init(queryID: "payment", credentialID: "card")]
                )
            )
            XCTFail("Expected typed refusal")
        } catch let error as WalletError {
            XCTAssertEqual(error, .paymentConsent(.missingTranslation, message: "Payment instructions unavailable"))
            XCTAssertEqual(error.localizedDescription, "Payment authorization could not be completed.")
        }
    }

    func testProximityStreamCompletesAtEveryTerminalStateWithoutForwardingLaterStates() async throws {
        let review = ProximityReview(reviewID: .init(value: UUID().uuidString), exchange: 1,
            documents: [.init(requestIndex: 0, documentType: "org.iso.18013.5.1.mDL", credentialOptions: [
                .init(credentialID: "fixture", label: "Identity", issuer: nil, validUntil: .distantFuture,
                    deviceAuthentication: .signature, requestedElements: [.init(namespace: "org.iso.18013.5.1",
                        elementIdentifier: "given_name", intentToRetain: false, satisfiesRequestedElements: [])])])],
            readerAuthentication: [], readerAuthenticationSummary: .absent, trustedReaderName: nil, useCases: [], applicationAuthorizations: [])
        let plan = ProximitySharingPlan(review: review, expiresAt: .distantFuture,
            readerCertificateSHA256: "display-fixture", bridge: DisplayOnlySharingPlanBridge())
        let unmatched = try ProximityUnsatisfiedRequest(documents: [.init(requestIndex: 0,
            documentType: "org.iso.18013.5.1.mDL", requestedElements: [
                .init(namespace: "org.iso.18013.5.1", elementIdentifier: "given_name", intentToRetain: false, satisfiesRequestedElements: []),
            ])])
        let terminals: [ProximityState] = [
            .preparationRequired(plan),
            .completed(exchanges: 1, declined: false), .noData(exchange: 2, unsatisfiedRequest: unmatched), .cancelled,
            .failed(.init(category: .transport, code: "closed", message: "Closed", recovery: .startNewSession)),
        ]
        for terminal in terminals {
            let bridge = TerminalProximityStreamBridge()
            let session = ProximitySession(bridge: bridge)
            bridge.continuation.yield(.terminating(exchange: 1))
            bridge.continuation.yield(terminal)
            bridge.continuation.yield(.preparing(profile: .iso180135Edition2DIS2026))
            bridge.continuation.finish()
            var values: [ProximityState] = []
            for await state in session.states { values.append(state) }
            XCTAssertEqual(values, [.terminating(exchange: 1), terminal])
        }
    }

    func testDerivedPresentationRulesAndRedactedServiceDescriptions() {
        let first = WalletConfiguration(presentation: .init(transactionDataProfiles: [.payment()]))
        var derived = first
        derived.presentation = .init(transactionDataProfiles: [])
        XCTAssertTrue(derived.presentation.transactionDataProfiles.isEmpty)
        XCTAssertEqual(first.presentation.transactionDataProfiles, [.payment()])
        let provider = WalletProviderConfiguration(baseURL: "https://provider.example", servicePath: "org.service",
            composition: .key, bearerToken: { "sentinel" })
        let attester = WalletAttestationConfiguration(baseURL: "https://issuer.example", attesterPath: "attest", bearerToken: "sentinel")
        XCTAssertFalse(String(reflecting: provider).contains("sentinel"))
        XCTAssertFalse(String(describing: attester).contains("sentinel"))
        XCTAssertFalse(String(reflecting: WalletConfiguration(
            issuance: .init(
                attestation: attester,
                walletProvider: { provider }
            )
        )).contains("sentinel"))
    }

    func testParsesKotlinInstantTimestampsWithOptionalFractionalSeconds() throws {
        let wholeSeconds = try XCTUnwrap(parseWalletISO8601Date("2026-07-21T17:20:00Z"))
        let fractionalSeconds = try XCTUnwrap(parseWalletISO8601Date("2026-07-21T17:20:00.123456Z"))
        let stored = wholeSeconds.addingTimeInterval(0.375)
        XCTAssertEqual(parseWalletISO8601Date(formatWalletISO8601Date(stored)), stored)

        XCTAssertEqual(
            fractionalSeconds.timeIntervalSinceReferenceDate,
            wholeSeconds.addingTimeInterval(0.123456).timeIntervalSinceReferenceDate,
            accuracy: 0.001
        )
    }

    func testPublicConfigurationUsesStableDefaults() {
        let configuration = WalletConfiguration()

        acceptsSendable(configuration)
        XCTAssertEqual(configuration.walletID, "default")
        XCTAssertFalse(configuration.registersDigitalCredentials)
        XCTAssertTrue(WalletConfiguration(registersDigitalCredentials: true).registersDigitalCredentials)
        XCTAssertTrue(configuration.persistence.databaseKeySource.isManaged)
        XCTAssertNil(configuration.persistence.credentialStore)
        XCTAssertNil(configuration.persistence.didStore)
        XCTAssertNil(configuration.issuance.attestation)
        XCTAssertNil(configuration.issuance.walletProvider)
        XCTAssertNil(configuration.issuance.keyAttestation)
        XCTAssertTrue(configuration.presentation.transactionDataProfiles.isEmpty)
        XCTAssertEqual(configuration.preferredLocales, Locale.preferredLanguages)
    }

    func testIssuanceCredentialPreviewRetainsLogoAccessibilityText() {
        let preview = IssuanceCredentialPreview(
            configurationID: "mdl",
            format: "mso_mdoc",
            display: .init(
                name: "Mobile Driving Licence",
                logoURI: "https://issuer.example/mdl.png",
                logoAltText: "Driving licence logo",
                backgroundColor: "#12107c",
                backgroundImageURI: "https://issuer.example/mdl-bg.png",
                textColor: "#FFFFFF"
            )
        )

        XCTAssertEqual(preview.display.logoAltText, "Driving licence logo")
        XCTAssertEqual(preview.display.backgroundColor, "#12107c")
        XCTAssertEqual(preview.display.backgroundImageURI, "https://issuer.example/mdl-bg.png")
        XCTAssertEqual(preview.display.textColor, "#FFFFFF")
    }

    func testIssuanceReferencesRejectBlankRestorationAndPreserveTheirEncodedValue() throws {
        let decoder = JSONDecoder()
        let encoder = JSONEncoder()
        let blank = try encoder.encode("  ")
        XCTAssertNil(DeferredIssuanceID(rawValue: ""))
        XCTAssertThrowsError(try decoder.decode(DeferredIssuanceID.self, from: blank))
        XCTAssertNil(IssuanceSessionID(rawValue: ""))
        XCTAssertNil(IssuanceAuthorizationID(rawValue: "  "))
        XCTAssertThrowsError(try decoder.decode(IssuanceSessionID.self, from: blank))
        XCTAssertThrowsError(try decoder.decode(IssuanceAuthorizationID.self, from: blank))
        let saved = try encoder.encode("retained")
        let id = try decoder.decode(IssuanceAuthorizationID.self, from: saved)
        XCTAssertEqual(try encoder.encode(id), saved)
    }

    func testIssuancePreviewResolvesItsTypedDocumentTitle() {
        let preview = IssuanceCredentialPreview(
            configurationID: "org.iso.18013.5.1.mDL",
            format: "mso_mdoc",
            doctype: "org.iso.18013.5.1.mDL"
        )

        XCTAssertEqual(
            CredentialTitles.displayName(for: preview),
            "Mobile Driving Licence"
        )
    }

    func testPublicPersistenceConfigurationUsesEncryptedDefault() {
        let configuration = WalletConfiguration(persistence: WalletPersistence(databaseKeySource: .managed))

        acceptsSendable(configuration.persistence)
        XCTAssertTrue(configuration.persistence.databaseKeySource.isManaged)
    }

    func testPublicPersistenceConfigurationAcceptsProvidedDatabaseKeyProvider() {
        let provider = FakeDatabaseKeyProvider()
        let configuration = WalletConfiguration(
            persistence: WalletPersistence(databaseKeySource: .provided(provider))
        )

        acceptsSendable(configuration.persistence)
        XCTAssertTrue(configuration.persistence.databaseKeySource.isProvided)
    }

    func testPublicPersistenceConfigurationAcceptsCustomCredentialStore() {
        let store = FakeCredentialStore()
        let configuration = WalletConfiguration(
            persistence: WalletPersistence(credentialStore: { _ in store })
        )

        acceptsSendable(configuration.persistence)
        XCTAssertNotNil(configuration.persistence.credentialStore)
    }

    func testPublicPersistenceConfigurationCombinesProvidedDatabaseKeyAndCustomCredentialStore() {
        let provider = FakeDatabaseKeyProvider()
        let store = FakeCredentialStore()
        let configuration = WalletConfiguration(
            persistence: WalletPersistence(
                databaseKeySource: .provided(provider),
                credentialStore: { _ in store }
            )
        )

        acceptsSendable(configuration.persistence)
        XCTAssertTrue(configuration.persistence.databaseKeySource.isProvided)
        XCTAssertNotNil(configuration.persistence.credentialStore)
    }

    func testPublicPersistenceExposesCredentialAndDidOverrides() {
        let credentialStore = FakeCredentialStore()
        let didStore = FakeDidStore()
        let persistence = WalletPersistence(
            credentialStore: { _ in credentialStore },
            didStore: { _ in didStore }
        )

        acceptsSendable(persistence)
        XCTAssertNotNil(persistence.credentialStore)
        XCTAssertNotNil(persistence.didStore)
    }

    func testDatabaseEncryptionKeyDescriptionRedactsMaterial() {
        let key = DatabaseEncryptionKey(
            material: Data([1, 2, 3, 4])
        )

        XCTAssertEqual(
            String(describing: key),
            "DatabaseEncryptionKey(material: <redacted>)"
        )
        XCTAssertEqual(String(reflecting: key), String(describing: key))
        XCTAssertFalse(String(describing: key).contains("1 bytes"))
        XCTAssertFalse(String(describing: key).contains("4 bytes"))
    }

    func testPublicModelsAreValueTypesAndEquatable() {
        let credential = Credential(
            id: "credential-1",
            format: "vc+sd-jwt",
            credentialDataJSON: #"{"given_name":"Ada"}"#,
            issuer: "https://issuer.example",
            subject: "did:key:subject",
            label: "PID",
            addedAt: nil
        )

        acceptsValue(credential)
        XCTAssertEqual(credential.id, "credential-1")
        XCTAssertEqual(credential.credentialDataJSON, #"{"given_name":"Ada"}"#)

        let storedCredential = StoredCredential(
            id: "stored-credential-1",
            serializedCredential: #"{"type":["VerifiableCredential"]}"#,
            format: "jwt_vc_json",
            label: "PID",
            addedAt: Date(timeIntervalSince1970: 1_700_000_000)
        )
        acceptsValue(storedCredential)

        let storedDid = StoredDid(
            did: "did:key:wallet",
            documentJSON: #"{"id":"did:key:wallet"}"#
        )
        acceptsValue(storedDid)
        XCTAssertEqual(storedDid.id, "did:key:wallet")

    }

    func testTimedKeyUseAuthorizationPolicyAndPreflightArePublicValueTypes() {
        let policy = WalletKeyUseAuthorizationPolicy.biometricTimedReuse(timeoutSeconds: 10)
        let preflight = WalletKeyUseAuthorizationPreflight.supported(
            effectivePolicy: policy,
            reuseEnforcement: .providerProcess,
            timeoutValidation: .providerConfigurationOnly
        )

        acceptsSendable(policy)
        acceptsSendable(preflight)
        XCTAssertEqual(
            preflight,
            .supported(
                effectivePolicy: policy,
                reuseEnforcement: .providerProcess,
                timeoutValidation: .providerConfigurationOnly
            )
        )
    }

    func testPresentationPreviewModelsAreValueTypesAndEquatable() throws {
        let preview = PresentationPreview(
            previewHandle: try! PresentationPreviewHandle(value: "presentation-preview-1"),
            request: try .init(
                clientID: "https://verifier.example",
                requestAuthentication: .unauthenticated,
                nonce: "nonce-1",
                responseEncryption: .notRequired,
                responseURI: URL(string: "https://verifier.example/direct-post")!,
                verifierMetadata: testVerifierMetadata,
                state: "state-1"
            ),
            credentialOptions: [
                try .init(
                    queryID: "pid",
                    credential: .init(
                        id: "credential-1",
                        format: "vc+sd-jwt",
                        issuer: "https://issuer.example",
                        subject: "did:key:subject",
                        label: "PID",
                    ),
                    multiple: true,
                    disclosures: [
                        .init(
                            path: "$.given_name",
                            valueJSON: #""Ada""#,
                            disposition: .selectable,
                            name: "given_name",
                            displayValue: "Ada"
                        )
                    ]
                )
            ],
            credentialRequirements: [
                try PresentationCredentialRequirement(options: [["pid"]])
            ]
        )

        XCTAssertFalse(String(describing: preview.request).contains("state-1"))
        let authentication = PresentationRequestAuthentication.authenticated(
            compactRequestObject: "private-jws", algorithm: "ES256", keyID: nil, clientIdentificationMethod: .preRegistered
        )
        XCTAssertFalse(String(describing: authentication).contains("private-jws"))
        let claims = PresentationCredentialClaims(queryID: "pid", credentialID: "one", format: "dc+sd-jwt",
                                                  claimsJSON: #"{"name":"private-name"}"#, wholeCredential: true, locations: [])
        XCTAssertFalse(String(describing: claims).contains("private-name"))
        acceptsSendable(preview)
        XCTAssertEqual(preview.request.responseEncryption, .notRequired)
        XCTAssertEqual(preview.credentialOptions.single?.credential.id, "credential-1")
        XCTAssertEqual(preview.credentialOptions.single?.multiple, true)
        XCTAssertEqual(preview.credentialOptions.single?.selection, PresentationCredentialSelection(queryID: "pid", credentialID: "credential-1"))
        XCTAssertEqual(preview.credentialOptions.single?.id, preview.credentialOptions.single?.selection.id)
        XCTAssertEqual(preview.credentialRequirements.single?.options, [["pid"]])
    }

    func testAuthenticatedRequestAuthenticationRetainsExactSecurityFacts() {
        let authentication = PresentationRequestAuthentication.authenticated(
            compactRequestObject: "signed-request-object",
            algorithm: "ES256",
            keyID: "verifier-kid",
            clientIdentificationMethod: .preRegistered
        )

        guard case let .authenticated(compactRequestObject, algorithm, keyID, clientIdentificationMethod) = authentication else {
            return XCTFail("Expected authenticated request object")
        }

        XCTAssertEqual(compactRequestObject, "signed-request-object")
        XCTAssertEqual(algorithm, "ES256")
        XCTAssertEqual(keyID, "verifier-kid")
        XCTAssertEqual(clientIdentificationMethod, .preRegistered)
    }

    func testSignedIssuerMetadataProvenanceRetainsTrustResolverFacts() {
        let provenance = MetadataProvenance.signed(
            SignedMetadataProvenance(
                compactJWT: "signed-metadata-jwt",
                algorithm: "EdDSA",
                keyID: "issuer-key",
                trustType: .trustedIssuer
            )
        )

        guard case let .signed(signed) = provenance else {
            return XCTFail("Expected signed issuer metadata provenance")
        }

        XCTAssertEqual(signed.compactJWT, "signed-metadata-jwt")
        XCTAssertEqual(signed.algorithm, "EdDSA")
        XCTAssertEqual(signed.keyID, "issuer-key")
        XCTAssertEqual(signed.trustType, .trustedIssuer)
    }

    func testWalletHasAsyncFacadeShape() async {
        let wallet = Wallet(configuration: .init(), bridge: FakeWalletCoreBridge())

        XCTAssertNotNil(wallet)
    }

    func testProximityConfigurationUsesStableNativeDefaults() throws {
        let configuration = ProximityConfiguration()

        acceptsSendable(configuration)
        XCTAssertEqual(configuration.profile, .iso180135Edition2DIS2026)
        XCTAssertEqual(configuration.readerPolicy, .allowAnonymousOrUntrusted)
        XCTAssertEqual(configuration.deviceAuthenticationPolicy, .signatureOnly)
        XCTAssertEqual(configuration.session, .qr())
        XCTAssertEqual(configuration.maximumMessageBytes, 1_048_576)
        XCTAssertTrue(configuration.applicationProfiles.isEmpty)
    }

    func testProximityConfigurationRepresentsCombinedNFCSessionPrecisely() throws {
        let ble = ProximityBLEConfiguration(roles: .peripheralServer, bearerPolicy: .gattOnly)
        let qr = try ProximityRetrievalOptions(
            bluetoothLowEnergy: ble,
            nfc: .init(maximumCommandDataLength: 4_095, maximumResponseDataLength: 4_096)
        )
        let session = ProximitySessionConfiguration.provisionalNFCV2(try .init(
            maximumCommandDataLength: 4_096, bluetoothLowEnergy: ble, qrFallback: qr
        ))
        let configuration = try ProximityConfiguration(session: session)
        XCTAssertEqual(configuration.session, session)
        XCTAssertEqual(configuration.session.qrRetrieval, qr)
    }

    func testProximitySessionConfigurationMatrix() throws {
        let ble = ProximityRetrievalOptions()
        let nfc = try ProximityRetrievalOptions(bluetoothLowEnergy: nil, nfc: .init())
        let plans = [ble, nfc, try .init(nfc: .init())]
        for retrieval in plans {
            XCTAssertEqual(try ProximityConfiguration(session: .qr(retrieval)).session, .qr(retrieval))
            for handover in [ProximityNFCHandover.staticHandover, .negotiatedHandover] {
                for qr in [nil] + plans.map(Optional.some) {
                    let session = ProximitySessionConfiguration.nfc(try .init(
                        handover: handover, retrieval: retrieval, qrFallback: qr
                    ))
                    XCTAssertEqual(try ProximityConfiguration(session: session).session.qrRetrieval, qr)
                }
            }
            let session = ProximitySessionConfiguration.provisionalNFCV2(try .init(qrFallback: retrieval))
            XCTAssertEqual(try ProximityConfiguration(session: session).session.qrRetrieval, retrieval)
        }
    }

    func testApplyingReaderTrustSettingsPreservesTransportConfiguration() throws {
        let configuration = try ProximityConfiguration(
            session: .provisionalNFCV2(.init(
                bluetoothLowEnergy: .init(roles: .peripheralServer, bearerPolicy: .gattOnly)
            )),
            maximumMessageBytes: 2_097_152
        )
        let updated = try ProximityReaderTrustSettings(readerPolicy: .requireTrusted).applying(to: configuration)
        XCTAssertEqual(updated.session, configuration.session)
        XCTAssertEqual(updated.readerPolicy, ProximityReaderPolicy.requireTrusted)
        XCTAssertEqual(updated.maximumMessageBytes, configuration.maximumMessageBytes)
    }

    func testHostProximityConfigurationRejectsInvalidBoundsAndConflictingPlans() throws {
        XCTAssertThrowsError(try ProximityDocumentRequestIndex(-1))
        XCTAssertNoThrow(try ProximityDocumentRequestIndex(Int(Int32.max)))
        XCTAssertThrowsError(try ProximityDocumentRequestIndex(Int(Int32.max) + 1))
        XCTAssertThrowsError(try ProximityReaderEvidence(scope: .wholeRequest, certificateChainDER: []))
        XCTAssertThrowsError(try ProximityReaderEvidence(scope: .wholeRequest, certificateChainDER: [Data([1])],
                                                        authenticationIndex: Int(Int32.max) + 1))
        XCTAssertThrowsError(try ProximityNFCRetrievalConfiguration(maximumCommandDataLength: 254))
        XCTAssertThrowsError(try ProximityNFCRetrievalConfiguration(maximumResponseDataLength: 65_537))
        XCTAssertThrowsError(try ProximityRetrievalOptions(bluetoothLowEnergy: nil))
        XCTAssertThrowsError(try ProximityNFCV2SessionConfiguration(maximumCommandDataLength: 0))
        let central = try ProximityRetrievalOptions(bluetoothLowEnergy: .init(roles: .centralClient))
        let peripheral = try ProximityRetrievalOptions(bluetoothLowEnergy: .init(roles: .peripheralServer))
        XCTAssertThrowsError(try ProximityNFCSessionConfiguration(handover: .staticHandover, retrieval: central,
                                                                 qrFallback: peripheral))
    }

    func testProximityConfigurationRepresentsWifiAwareWithoutEnablingBLE() throws {
        let wifiAware = true
        let conventional = try ProximityRetrievalOptions(
            bluetoothLowEnergy: nil,
            wifiAware: wifiAware
        )
        let provisionalNFCV2 = try ProximityNFCV2SessionConfiguration(
            wifiAware: wifiAware
        )

        XCTAssertNil(conventional.bluetoothLowEnergy)
        XCTAssertEqual(conventional.wifiAware, wifiAware)
        XCTAssertNil(provisionalNFCV2.bluetoothLowEnergy)
        XCTAssertEqual(provisionalNFCV2.wifiAware, wifiAware)
        let remediations: [ProximityRemediationAction] = [
            .requestNearbyWifiPermission,
            .requestLocalNetworkPermission,
            .enableWifi,
        ]
        let unavailable = ProximityTransportCapability(
            implemented: true,
            profilePermitted: true,
            runtime: .unavailable(.init(category: .capability, code: "wifi_unavailable", message: "Wi-Fi unavailable", recovery: .retryPrerequisites), remediationActions: remediations),
            selected: true
        )
        XCTAssertEqual(unavailable.remediationActions, remediations)
    }

    func testWifiOnlyQRFallbackAndNFCV2DeriveIndependentViableRoutes() throws {
        let wifiOnly = try ProximityRetrievalOptions(bluetoothLowEnergy: nil, wifiAware: true)
        for nfcAvailable in [false, true] {
            for wifiAvailable in [false, true] {
                func capability(_ available: Bool, selected: Bool) -> ProximityTransportCapability {
                    .init(implemented: true, profilePermitted: true,
                        runtime: available ? .available : .unavailable(.init(category: .capability,
                            code: "unavailable", message: "Unavailable", recovery: .retryPrerequisites), remediationActions: []),
                        selected: selected)
                }
                let result = ProximityCapabilities(
                    profile: .iso180135Edition2DIS2026,
                    session: .provisionalNFCV2(try .init(qrFallback: wifiOnly, wifiAware: true)),
                    qrEngagement: capability(true, selected: true),
                    nfcEngagement: capability(nfcAvailable, selected: true),
                    bluetoothLowEnergy: capability(false, selected: false),
                    nfcRetrieval: capability(false, selected: false),
                    nfcV2Retrieval: capability(nfcAvailable, selected: true),
                    wifiAwareRetrieval: capability(wifiAvailable, selected: true))
                XCTAssertEqual(result.qrMayStart, wifiAvailable)
                XCTAssertEqual(result.nfcMayStart, nfcAvailable)
                XCTAssertEqual(result.mayStart, nfcAvailable || wifiAvailable)
            }
        }
    }

    func testProximityReaderEvidenceRetainsAuthenticationStatementIndex() throws {
        let evidence = try ProximityReaderEvidence(
            scope: .wholeRequest,
            certificateChainDER: [Data([0x30, 0x00])],
            authenticationIndex: 1
        )

        XCTAssertEqual(evidence.authenticationIndex, 1)
        XCTAssertNil(evidence.scope.documentRequestIndex)
    }

    #if canImport(WalletCore) && os(iOS)
    func testConfiguredReaderTrustFacadeKeepsMalformedEvidenceUntrusted() async throws {
        let trustAnchorBase64 = [
            "MIIBjjCCATOgAwIBAgIIQAAAAAAAAAEwCgYIKoZIzj0EAwIwGjEYMBYGA1UEAwwP",
            "UklDQUwgVGVzdCBSb290MB4XDTI2MDgzMDIwNDIwNloXDTI3MDgzMDIwNDIwNlow",
            "GjEYMBYGA1UEAwwPUklDQUwgVGVzdCBSb290MFkwEwYHKoZIzj0CAQYIKoZIzj0D",
            "AQcDQgAE4Fc8ezWNtclkN8nWzjzYGxLUF0J6FO0r8pq5/YWiprJBGwTK0CIcesf",
            "DL+/pxMofjHC5p4TRlb4yuCg9XlIW46NjMGEwHwYDVR0jBBgwFoAU0wI39+8eny",
            "K9prUvHV4RWCaylxkwDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAQYwHQ",
            "YDVR0OBBYEFNMCN/fvHp8ivaa1Lx1eEVgmspcZMAoGCCqGSM49BAMCA0kAMEYCIQ",
            "DYcsOwU11G+fme3xD2EgCgE45qXt3Rg8nhJY2IuA2+3QIhALVJKhK8NfsJMONZo",
            "8amHvX43b2PuSWhmB3DHufEOnE0",
        ].joined()
        let trustAnchor = try XCTUnwrap(Data(base64Encoded: trustAnchorBase64))
        let evaluator = ProximityConfiguredReaderTrustEvaluator(
            configuration: try ProximityReaderTrustConfiguration(
                trustAnchors: [
                    try ProximityReaderTrustAnchor(certificateDER: trustAnchor)
                ]
            )
        )

        let decision = try await evaluator.evaluate(
            ProximityReaderEvidence(
                scope: .wholeRequest,
                certificateChainDER: [Data([0x02])]
            )
        )

        XCTAssertEqual(decision.state, .validButUntrusted)
        XCTAssertEqual(decision.certificatePath, .invalid)
        XCTAssertEqual(decision.revocation, .notChecked)
        XCTAssertEqual(decision.rical, .notEvaluated)
    }
    #endif

    func testProximityHolderAuthorizationKeepsPerDocumentMethods() {
        let authorization = ProximityHolderAuthorization(
            reviewID: ProximityReviewID(value: UUID().uuidString),
            exchange: 2,
            requests: [
                ProximityHolderAuthorizationRequest(
                    requestIndex: 0,
                    credentialID: "signature-credential",
                    deviceAuthentication: .signature
                ),
                ProximityHolderAuthorizationRequest(
                    requestIndex: 1,
                    credentialID: "mac-credential",
                    deviceAuthentication: .mac
                )
            ]
        )

        XCTAssertEqual(authorization.requests.map(\.requestIndex), [0, 1])
        XCTAssertEqual(authorization.requests.map(\.deviceAuthentication), [.signature, .mac])
    }

    func testConcurrentCloseWaitsForCleanupEvenWhenTheFirstCallerIsCancelled() async throws {
        let entered = AsyncStream<Void>.makeStream()
        let release = AsyncStream<Void>.makeStream()
        let bridge = FakeProximityPresentationSessionBridge()
        bridge.cleanup = {
            entered.continuation.finish()
            for await _ in release.stream {}
        }
        let session = ProximitySession(bridge: bridge)
        let first = Task { await session.close() }
        for await _ in entered.stream {}
        first.cancel()
        let second = Task {
            await session.close()
            return bridge.cleanupFinished
        }
        await session.presentNfc()
        release.continuation.finish()
        let finished = await second.value
        await first.value
        XCTAssertTrue(finished)
        XCTAssertEqual(bridge.closeCalls, 1)
        XCTAssertEqual(bridge.presentNfcCalls, 0)
    }

    func testProximityFacadeForwardsCapabilitiesAndOwnsSessionLifecycle() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)

        let capabilities = try await wallet.proximityPresentationCapabilities()
        XCTAssertTrue(capabilities.mayStart)

        let session = try await wallet.startProximityPresentation()
        await session.presentNfc()
        var states = session.states.makeAsyncIterator()
        let firstState = await states.next()
        XCTAssertEqual(firstState, .checkingPrerequisites(capabilities))
        let actionResult = try await session.dispatch(.cancel)
        XCTAssertEqual(actionResult, .accepted)
        await session.close()
        await session.close()
        await session.presentNfc()

        XCTAssertEqual(bridge.proximityCapabilityCalls, 1)
        XCTAssertEqual(bridge.proximitySessionStarts, 1)
        XCTAssertEqual(bridge.proximitySession.dispatches, [.cancel])
        XCTAssertEqual(bridge.proximitySession.closeCalls, 1)
        XCTAssertEqual(bridge.proximitySession.presentNfcCalls, 1)
    }

    func testProximityCapabilitiesAllowUnavailableSelectedAlternatives() throws {
        let available = ProximityTransportCapability(
            implemented: true,
            profilePermitted: true,
            runtime: .available,
            selected: true
        )
        let unavailable = ProximityTransportCapability(
            implemented: false,
            profilePermitted: true,
            runtime: .notChecked,
            selected: true
        )
        let capabilities = ProximityCapabilities(
            profile: .iso180135Edition2DIS2026,
            session: .nfc(try .init(handover: .staticHandover, retrieval: .init(), qrFallback: .init())),
            qrEngagement: available,
            nfcEngagement: unavailable,
            bluetoothLowEnergy: available,
            nfcRetrieval: unavailable,
            nfcV2Retrieval: unavailable,
            wifiAwareRetrieval: unavailable
        )

        XCTAssertTrue(capabilities.mayStart)
        XCTAssertTrue(capabilities.nfcEngagement.selected)
        XCTAssertFalse(capabilities.nfcEngagement.mayStart)
    }

    func testProximityScopeOutcomeAndRuntimeFactsAreIndependent() throws {
        let evidence = try ProximityReaderEvidence(
            scope: .document(index: 2),
            certificateChainDER: [Data([0x30, 0x00])],
            authenticationIndex: 0
        )
        XCTAssertEqual(evidence.scope.documentRequestIndex, 2)
        let absent = ProximityReaderAuthentication(scope: .wholeRequest, outcome: .absent, authenticationIndex: 0, readerIndex: nil)
        XCTAssertEqual(absent.validity, .absent)
        XCTAssertEqual(absent.trust, .notEvaluated)
        let capability = ProximityTransportCapability(
            implemented: true, profilePermitted: true, runtime: .notChecked, selected: false
        )
        XCTAssertNil(capability.unavailable)
        XCTAssertFalse(capability.runtimeAvailable)
        XCTAssertEqual(capability.remediationActions, [])
        let error = ProximityError(
            category: .transport, code: "link_lost", message: "Link lost", recovery: .startNewSession
        )
        XCTAssertEqual(error.recovery, .startNewSession)
    }

    func testProximityActionsCarryTheReviewIdentityThroughTheFacade() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        let session = try await wallet.startProximityPresentation()
        let reviewID = ProximityReviewID(value: UUID().uuidString)
        let submission = try ProximitySubmission(documents: [
            try ProximityDocumentSubmission(requestIndex: 0, credentialID: "credential-1", disclosedElements: [
                try ProximityElementReference(namespace: "org.example", elementIdentifier: "name")
            ])
        ])
        _ = try await session.dispatch(.approve(reviewID: reviewID, submission: submission))
        _ = try await session.dispatch(.decline(reviewID: reviewID))
        XCTAssertEqual(bridge.proximitySession.dispatches, [
            .approve(reviewID: reviewID, submission: submission), .decline(reviewID: reviewID)
        ])
        await session.close()
    }

    func testProximityCapabilitiesDoNotBorrowBearersFromAnotherRoute() throws {
        let available = ProximityTransportCapability(
            implemented: true, profilePermitted: true, runtime: .available, selected: true
        )
        let unavailable = ProximityTransportCapability(
            implemented: true, profilePermitted: true, runtime: .notChecked, selected: true
        )
        for session in [
            ProximitySessionConfiguration.nfc(try .init(
                handover: .staticHandover, retrieval: .init(),
                qrFallback: try .init(bluetoothLowEnergy: nil, nfc: .init())
            )),
            .provisionalNFCV2(try .init(qrFallback: try .init(bluetoothLowEnergy: nil, nfc: .init())))
        ] {
            let capabilities = ProximityCapabilities(
                profile: .iso180135Edition2DIS2026,
                session: session,
                qrEngagement: available,
                nfcEngagement: unavailable,
                bluetoothLowEnergy: available,
                nfcRetrieval: unavailable,
                nfcV2Retrieval: available,
                wifiAwareRetrieval: unavailable
            )
            XCTAssertFalse(capabilities.qrMayStart)
            XCTAssertFalse(capabilities.nfcMayStart)
            XCTAssertFalse(capabilities.mayStart)
        }
    }

    func testPreflightDistinguishesInheritingTheWalletPolicyFromUnprotectedUse() async throws {
        let wallet = Wallet(bridge: FakeWalletCoreBridge())
        let inherited = try await wallet.keyUseAuthorizationPreflight()
        let unprotected = try await wallet.keyUseAuthorizationPreflight(policy: .explicit(.none))
        XCTAssertEqual(inherited, .supported(effectivePolicy: .biometricCurrentSet, reuseEnforcement: nil, timeoutValidation: nil))
        XCTAssertEqual(unprotected, .supported(effectivePolicy: .none, reuseEnforcement: nil, timeoutValidation: nil))
    }

    func testIssuanceSessionOperationsForwardTypedInputs() async throws {
        let bridge = FakeWalletCoreBridge()
        bridge.issuanceOutcomeResult = .stored(
            sessionID: IssuanceSessionID(rawValue: "issuance-session-1")!,
            stored: [.init(id: "credential-1")]
        )
        let wallet = Wallet(bridge: bridge)
        let request = IssuanceRequest(
            offer: URL(string: "openid-credential-offer://issuer.example")!,
            keyID: "key-1",
            did: "did:key:holder"
        )
        let bindings = try await wallet.createIssuanceHolderKeys(count: 2)
        let selections = [try IssuanceCredentialSelection(configurationID: "identity", holders: .existing(bindings))]

        let session = try await wallet.startIssuance(request)
        guard case .preAuthorized(let preAuthorized) = session.grant else { return XCTFail("Expected pre-authorized offer") }
        XCTAssertEqual(preAuthorized.authorizationServer, "https://authorization.example")
        XCTAssertTrue(preAuthorized.requiresClientID())
        XCTAssertTrue(preAuthorized.requiresClientID(credentials: selections))
        let plain = try IssuanceCredentialSelection(configurationID: "plain", holders: .existing(bindings))
        XCTAssertFalse(preAuthorized.requiresClientID(credentials: [plain]))
        let preAuthorizedOutcome = try await preAuthorized.accept(transactionCode: "1234", credentials: selections, clientID: "ios-client")
        bridge.issuanceSessionResult = .init(id: session.id.rawValue,
            offer: .init(grant: .authorizationCode, issuer: session.offer.issuer, credentials: [], transactionCode: nil),
            authorizationServer: "https://browser.example", clientIDRequiredFor: [], holderBindingRequirements: [:], acceptedCredentials: nil)
        let browserSession = try await wallet.startIssuance(request)
        guard case .authorizationCode(let browser) = browserSession.grant else { return XCTFail("Expected browser offer") }
        XCTAssertEqual(browser.authorizationServer, "https://browser.example")
        let authorization = try await browser.beginAuthorization(using: .init(clientID: "ios-client", redirectURI: URL(string: "wallet.example:/callback")!), credentials: selections)
        let callbackURL = URL(string: "wallet.example:/callback?code=authorization-code")!
        let authorizationOutcome = try await wallet.completeAuthorization(authorization.id, callback: callbackURL)
        let cancellationOutcome = try await wallet.cancelIssuance(sessionID: session.id)
        let deferredOutcome = try await wallet.resumeDeferredIssuance(.init(rawValue: "deferred-1")!)
        try await wallet.discardDeferredIssuance(.init(rawValue: "deferred-2")!)
        XCTAssertEqual(bridge.discardedDeferredCredentialIDs, ["deferred-2"])

        XCTAssertEqual(authorization.id.rawValue, browserSession.id.rawValue)
        XCTAssertEqual(authorization.request.url.absoluteString, "https://issuer.example/authorize")
        XCTAssertEqual(preAuthorizedOutcome, bridge.issuanceOutcomeResult)
        XCTAssertEqual(authorizationOutcome, bridge.issuanceOutcomeResult)
        XCTAssertEqual(cancellationOutcome, bridge.issuanceOutcomeResult)
        XCTAssertEqual(deferredOutcome, bridge.issuanceOutcomeResult)
        XCTAssertEqual(bridge.issuanceRequests, [request, request])
        XCTAssertEqual(bridge.authorizationStartSessionIDs, [session.id.rawValue])
        XCTAssertEqual(bridge.createdHolderKeyCounts, [2])
        XCTAssertEqual(bridge.authorizationSelections, [selections])
        XCTAssertEqual(bridge.preAuthorizedSelections, [selections])
        XCTAssertEqual(bridge.preAuthorizedIssuanceCalls.count, 1)
        XCTAssertEqual(bridge.preAuthorizedIssuanceCalls.first?.sessionID, session.id.rawValue)
        XCTAssertEqual(bridge.preAuthorizedIssuanceCalls.first?.clientID, "ios-client")
        XCTAssertEqual(bridge.preAuthorizedIssuanceCalls.first?.transactionCode, "1234")
        XCTAssertEqual(bridge.authorizationIssuanceCalls.count, 1)
        XCTAssertEqual(bridge.authorizationIssuanceCalls.first?.0, session.id.rawValue)
        XCTAssertEqual(bridge.authorizationIssuanceCalls.first?.1, callbackURL)
        XCTAssertEqual(bridge.cancelledIssuanceSessionIDs, [session.id.rawValue])
        XCTAssertEqual(bridge.resumedDeferredCredentialIDs, ["deferred-1"])
    }

    func testIssuanceFailureKeepsStoredAndDeferredProgressAndRecoveryListing() async throws {
        let bridge = FakeWalletCoreBridge()
        let pending = DeferredCredential(id: .init(rawValue: "handle")!, credentialConfigurationID: "identity", intervalSeconds: 5,
            credentialIdentifier: "dataset-a")
        let failure = IssuanceFailure(code: .network, message: "Issuer unavailable",
            targetFailure: IssuanceTargetFailure(target: .init(configurationID: "identity", credentialIdentifier: "dataset-b"),
                stage: .request, notAttempted: [.init(configurationID: "identity", credentialIdentifier: "dataset-c")]))
        bridge.issuanceOutcomeResult = .failed(sessionID: IssuanceSessionID(rawValue: "session")!, error: failure,
            stored: [.init(id: "stored")], deferredCredentials: [pending])
        bridge.deferredCredentialsResult = [pending]
        let wallet = Wallet(bridge: bridge)
        let session = try await wallet.startIssuance(.init(offer: URL(string: "https://issuer.example/offer")!))
        guard case .preAuthorized(let offer) = session.grant else { return XCTFail("Expected pre-authorized offer") }
        let result = try await offer.accept(clientID: "ios-client")
        XCTAssertEqual(result, bridge.issuanceOutcomeResult)
        let recovered = try await wallet.listDeferredIssuance()
        XCTAssertEqual(recovered, [pending])
        acceptsSendable(result)
    }

    func testCredentialsReturnsWalletCredentials() async throws {
        let credential = Credential(
            id: "credential-1",
            format: "vc+sd-jwt",
            credentialDataJSON: #"{"given_name":"Ada"}"#,
            issuer: "https://issuer.example",
            subject: "did:key:subject",
            label: "PID",
            addedAt: Date(timeIntervalSince1970: 1_700_000_000)
        )
        let bridge = FakeWalletCoreBridge()
        bridge.credentialsResult = [credential]
        let wallet = Wallet(bridge: bridge)

        let result = try await wallet.credentials()

        XCTAssertEqual(result, [credential])
        XCTAssertEqual(bridge.credentialsCallCount, 1)
    }

    func testAlreadyCancelledDeletionLeavesStorageAlone() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)
        let deletion = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            try await wallet.deleteLocalData()
        }
        do {
            try await deletion.value
            XCTFail("Expected cancellation before erasure")
        } catch is CancellationError {}
        XCTAssertEqual(bridge.deleteLocalDataCallCount, 0)
    }

    func testDeleteLocalDataForwardsToBridge() async throws {
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)

        try await wallet.deleteLocalData()

        XCTAssertEqual(bridge.deleteLocalDataCallCount, 1)
    }

    func testDeleteCredentialForwardsToBridge() async throws {
        let bridge = FakeWalletCoreBridge()
        bridge.deleteCredentialResult = true
        let wallet = Wallet(bridge: bridge)

        let removed = try await wallet.deleteCredential(id: "cred-1")

        XCTAssertTrue(removed)
        XCTAssertEqual(bridge.deleteCredentialCalls, ["cred-1"])
    }

    func testPreviewPresentationForwardsRequestAndReturnsPreview() async throws {
        let request = URL(string: "openid4vp://verifier.example?request_uri=abc")!
        let bridge = FakeWalletCoreBridge()
        bridge.previewResult = .ready(
            .init(
                previewHandle: try! PresentationPreviewHandle(value: "presentation-preview-1"),
                request: try .init(
                    clientID: "https://verifier.example",
                    requestAuthentication: .unauthenticated,
                    nonce: "nonce-1",
                    responseEncryption: .required(
                        ResponseEncryptionDetails(
                            keyManagementAlgorithm: "ECDH-ES",
                            contentEncryptionAlgorithm: "A256GCM",
                            verifierKeyID: "verifier-key-1",
                            verifierKeyThumbprint: "thumbprint-1"
                        )
                    ),
                    responseURI: URL(string: "https://verifier.example/direct-post")!,
                    verifierMetadata: testVerifierMetadata,
                    state: nil
                ),
                credentialOptions: [
                    try .init(
                        queryID: "pid",
                        credential: .init(
                            id: "credential-1",
                            format: "vc+sd-jwt",
                            label: "PID",
                        ),
                        multiple: true,
                        disclosures: []
                    )
                ]
            )
        )
        let wallet = Wallet(bridge: bridge)

        let result = try await wallet.previewPresentation(request: request)

        guard case .ready(let preview) = result else {
            return XCTFail("Expected a ready preview")
        }
        XCTAssertEqual(preview.request.clientID, "https://verifier.example")
        XCTAssertEqual(
            preview.request.responseEncryption,
            .required(
                ResponseEncryptionDetails(
                    keyManagementAlgorithm: "ECDH-ES",
                    contentEncryptionAlgorithm: "A256GCM",
                    verifierKeyID: "verifier-key-1",
                    verifierKeyThumbprint: "thumbprint-1"
                )
            )
        )
        XCTAssertEqual(preview.credentialOptions.single?.credential.id, "credential-1")
        XCTAssertEqual(preview.credentialOptions.single?.multiple, true)
        XCTAssertEqual(bridge.previewCalls, [request])
    }

    func testPreviewPresentationReturnsTypedProtocolError() async throws {
        let request = URL(string: "openid4vp://verifier.example?request_uri=abc")!
        let requestInfo = try PartialPresentationRequest(
            clientID: "https://verifier.example",
            requestAuthentication: .unauthenticated,
            responseEncryption: .notRequired,
            responseURI: URL(string: "https://verifier.example/callback")!,
            verifierMetadata: testVerifierMetadata
        )
        XCTAssertFalse(String(describing: requestInfo).contains("verifier.example"))
        let bridge = FakeWalletCoreBridge()
        bridge.previewResult = .invalid(
            .init(
                previewHandle: try! PresentationPreviewHandle(value: "invalid-presentation-preview"),
                request: requestInfo,
                code: .invalidTransactionData,
                message: "Unsupported transaction_data type"
            )
        )
        let wallet = Wallet(bridge: bridge)

        let result = try await wallet.previewPresentation(request: request)

        XCTAssertEqual(
            result,
            .invalid(.init(
                previewHandle: try! PresentationPreviewHandle(value: "invalid-presentation-preview"),
                request: requestInfo,
                code: .invalidTransactionData,
                message: "Unsupported transaction_data type"
            ))
        )
        XCTAssertEqual(bridge.previewCalls, [request])
    }

    func testSubmitPresentationForwardsSelectionAndReturnsResult() async throws {
        let previewHandle = try! PresentationPreviewHandle(value: "presentation-preview-1")
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)

        let review = try await wallet.reviewPresentation(
            previewHandle: previewHandle,
            selection: .init(
                credentials: [PresentationCredentialSelection(queryID: "pid", credentialID: "credential-1")],
                disclosures: [PresentationDisclosureSelection(queryID: "pid", credentialID: "credential-1", path: "$.given_name")]
            ),
            did: "did:key:wallet"
        )

        _ = try await wallet.submitPresentation(review)
        XCTAssertEqual(bridge.submitCalls.count, 1)
        XCTAssertEqual(bridge.submitCalls.first?.previewHandle, previewHandle)
        XCTAssertEqual(bridge.submitCalls.first?.selectedCredentialOptions, [PresentationCredentialSelection(queryID: "pid", credentialID: "credential-1")])
        XCTAssertEqual(bridge.submitCalls.first?.selectedDisclosureOptions, [PresentationDisclosureSelection(queryID: "pid", credentialID: "credential-1", path: "$.given_name")])
        XCTAssertEqual(bridge.submitCalls.first?.did, "did:key:wallet")
    }

    func testPresentationErrorCodesMatchOpenID4VPValues() {
        XCTAssertEqual(
            [
                PresentationErrorCode.accessDenied.errorCode,
                PresentationErrorCode.invalidRequest.errorCode,
                PresentationErrorCode.invalidClient.errorCode,
                PresentationErrorCode.invalidScope.errorCode,
                PresentationErrorCode.unauthorizedClient.errorCode,
                PresentationErrorCode.unsupportedResponseType.errorCode,
                PresentationErrorCode.serverError.errorCode,
                PresentationErrorCode.temporarilyUnavailable.errorCode,
                PresentationErrorCode.vpFormatsNotSupported.errorCode,
                PresentationErrorCode.invalidRequestURIMethod.errorCode,
                PresentationErrorCode.invalidTransactionData.errorCode,
                PresentationErrorCode.walletUnavailable.errorCode,
            ],
            [
                "access_denied",
                "invalid_request",
                "invalid_client",
                "invalid_scope",
                "unauthorized_client",
                "unsupported_response_type",
                "server_error",
                "temporarily_unavailable",
                "vp_formats_not_supported",
                "invalid_request_uri_method",
                "invalid_transaction_data",
                "wallet_unavailable",
            ]
        )
    }

    func testRejectPresentationForwardsErrorDetailsAndReturnsResult() async throws {
        let handle = try! PresentationPreviewHandle(value: "presentation-preview-1")
        let bridge = FakeWalletCoreBridge()
        let responseURL = URL(string: "https://verifier.example/callback?error=access_denied")!
        bridge.rejectResult = .openURL(responseURL)
        let wallet = Wallet(bridge: bridge)

        let result = try await wallet.rejectPresentation(
            previewHandle: handle,
            error: .accessDenied,
            errorDescription: "User declined"
        )

        XCTAssertEqual(bridge.rejectCalls.count, 1)
        XCTAssertEqual(bridge.rejectCalls.first?.previewHandle, handle)
        XCTAssertEqual(bridge.rejectCalls.first?.error, .accessDenied)
        XCTAssertEqual(bridge.rejectCalls.first?.errorDescription, "User declined")
        XCTAssertEqual(result, .openURL(responseURL))
    }

    func testRejectPresentationForwardsTypedHandle() async throws {
        let handle = try! PresentationPreviewHandle(value: "presentation-preview-1")
        let bridge = FakeWalletCoreBridge()
        let wallet = Wallet(bridge: bridge)

        _ = try await wallet.rejectPresentation(previewHandle: handle)

        XCTAssertEqual(bridge.rejectCalls.first?.previewHandle, handle)
        XCTAssertEqual(String(describing: handle), "PresentationPreviewHandle(<redacted>)")
    }

    func testDigitalCredentialCapabilitiesReflectBridgeRuntimeSupport() async throws {
        let bridge = FakeWalletCoreBridge()
        bridge.digitalCredentialCapabilitiesResult = .init(
            platform: "iOS IdentityDocumentServices",
            platformAvailable: true,
            minimumOSVersion: "iOS/iPadOS 26",
            registrationAvailable: true,
            capabilities: []
        )

        let wallet = Wallet(bridge: bridge)
        let capabilities = await wallet.digitalCredentialCapabilities()
        XCTAssertEqual(capabilities, bridge.digitalCredentialCapabilitiesResult)
        bridge.registrationResult = .unavailable(reason: "App Group unavailable")
        let refreshed = try await wallet.refreshDigitalCredentialRegistration()
        XCTAssertEqual(refreshed, bridge.registrationResult)
        let withdrawn = try await wallet.withdrawDigitalCredentialRegistration()
        XCTAssertEqual(withdrawn, .projectionSaved(entryCount: 0, unavailableReason: nil))
    }

    func testAnnexCPreviewAndSubmissionForwardTwoPhaseRequestData() async throws {
        let parsed = AnnexCParsedRequest(
            documents: [.init(documentType: "org.iso.18013.5.1.mDL", intentToRetain: ["org.iso.18013.5.1": ["family_name": true]], mandatory: false)],
            readerCertificateChains: []
        )
        let bridge = FakeWalletCoreBridge()
        bridge.annexCPreviewResult = .init(
            requestID: "request-1",
            verifiedOrigin: "https://verifier.example",
            parsedRequest: parsed,
            credentialOptions: [],
            credentialRequirements: [],
            readerTrust: .pendingRawRequest
        )
        bridge.digitalCredentialResponseResult = .init(protocolIdentifier: "org-iso-mdoc", dataJSON: #"{"response":"ciphertext"}"#)
        let wallet = Wallet(bridge: bridge)

        let preview = try await wallet.previewAnnexCPresentation(
            parsedRequest: parsed,
            verifiedOrigin: "https://verifier.example",
            selectedRegistryEntryIDs: ["opaque-entry"]
        )
        let response = try await wallet.submitAnnexCPresentation(AnnexCSubmission(
            preview: preview,
            deviceRequestBase64URL: "device-request",
            encryptionInfoBase64URL: "encryption-info",
            selectedCredentialOptions: []
        ))

        XCTAssertEqual(bridge.annexCPreviewCalls.single?.selectedRegistryEntryIDs, ["opaque-entry"])
        XCTAssertEqual(bridge.annexCSubmitCalls.single?.deviceRequestBase64URL, "device-request")
        XCTAssertEqual(response, bridge.digitalCredentialResponseResult)
    }

    func testDismissalForwardsTheAnnexCHandle() async throws {
        let bridge = FakeWalletCoreBridge()
        try await Wallet(bridge: bridge).discardAnnexCPreview(requestID: "dismissed")
        XCTAssertEqual(bridge.discardedAnnexCIDs, ["dismissed"])
        XCTAssertTrue(bridge.annexCSubmitCalls.isEmpty)
    }

    func testBridgeErrorsSurfaceAsWalletErrors() async {
        let bridge = FakeWalletCoreBridge()
        bridge.error = .invalidInput("missing offer")
        let wallet = Wallet(bridge: bridge)
        let request = IssuanceRequest(
            offer: URL(string: "openid-credential-offer://issuer.example")!
        )

        do {
            _ = try await wallet.startIssuance(request)
            XCTFail("Expected start issuance to throw")
        } catch let error as WalletError {
            XCTAssertEqual(error, .invalidInput("missing offer"))
        } catch {
            XCTFail("Expected WalletError, got \(error)")
        }
    }

    func testEventsReturnsBridgeEventStream() async {
        let event = WalletEvent.issuanceOfferResolved
        let bridge = FakeWalletCoreBridge(events: [event])
        let wallet = Wallet(bridge: bridge)

        let events = await wallet.events
        var iterator = events.makeAsyncIterator()

        let first = await iterator.next()
        let second = await iterator.next()

        XCTAssertEqual(first, event)
        XCTAssertEqual(first?.phase, .issuance)
        XCTAssertEqual(first?.status, .progress)
        XCTAssertNil(second)
    }

    func testWalletEventsHaveAClosedNamePhaseAndStatusMapping() {
        let completed = WalletEvent.issuanceCompleted
        let failed = WalletEvent.presentationFailed

        XCTAssertEqual(completed.rawValue, "issuance_completed")
        XCTAssertEqual(completed.phase, .issuance)
        XCTAssertEqual(completed.status, .completed)
        XCTAssertEqual(failed.rawValue, "presentation_failed")
        XCTAssertEqual(failed.phase, .presentation)
        XCTAssertEqual(failed.status, .failed)
        XCTAssertEqual(WalletEvent.presentationResponsePrepared.rawValue, "presentation_response_prepared")
        XCTAssertEqual(WalletEvent.presentationResponsePrepared.status, .progress)
        XCTAssertNil(WalletEvent(rawValue: "presentation_submitted"))
    }

    func testFormattingIssuanceInputsAndReferencesOmitsTheirValues() throws {
        let token = "private-example"
        let url = try XCTUnwrap(URL(string: "https://issuer.example/offer/" + token))
        XCTAssertFalse(String(describing: IssuanceRequest(offer: url)).contains(token))
        XCTAssertFalse(String(describing: IssuanceSessionID(rawValue: token)).contains(token))
        XCTAssertFalse(String(describing: IssuanceAuthorizationID(rawValue: token)).contains(token))
    }

    func testPresentationModelValidationRejectsInvalidStates() {
        XCTAssertFalse(PartialPresentationRequest.hasValidClientID(" "))
        XCTAssertTrue(PartialPresentationRequest.hasValidClientID("https://verifier.example"))

        XCTAssertFalse(PresentationCredentialRequirement.hasValidOptions([]))
        XCTAssertFalse(PresentationCredentialRequirement.hasValidOptions([[]]))
        XCTAssertFalse(PresentationCredentialRequirement.hasValidOptions([[" "]]))
        XCTAssertTrue(PresentationCredentialRequirement.hasValidOptions([["pid 1", "age.credential"]]))

        XCTAssertFalse(PresentationRequest.hasRequiredFields(clientID: "", nonce: "nonce"))
        XCTAssertFalse(PresentationRequest.hasRequiredFields(clientID: "client", nonce: " "))
        XCTAssertTrue(PresentationRequest.hasRequiredFields(clientID: "client", nonce: "nonce"))

        XCTAssertTrue(DisclosureDisposition.selectable.selectivelyDisclosable)
        XCTAssertFalse(DisclosureDisposition.fixedSelective.selectable)
        XCTAssertTrue(DisclosureDisposition.requiredSelective.required)
        XCTAssertFalse(DisclosureDisposition.additionalCleartext.requested)
    }

    private func acceptsValue<T: Sendable & Equatable>(_: T) {}

    private func acceptsSendable<T: Sendable>(_ value: T) {
        _ = value
    }
}

private extension DatabaseKeySource {
    var isManaged: Bool {
        switch self {
        case .managed:
            return true
        case .provided:
            return false
        }
    }

    var isProvided: Bool {
        switch self {
        case .managed:
            return false
        case .provided:
            return true
        }
    }
}

private struct FakeDatabaseKeyProvider: DatabaseEncryptionKeyProvider {
    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
        DatabaseEncryptionKey(material: Data(repeating: 7, count: 32))
    }

    func deleteKey(walletID: String, databaseName: String) async throws {
        _ = walletID
        _ = databaseName
    }
}

private final class FakeCredentialStore: WalletCredentialStore, @unchecked Sendable {
    private var entries: [StoredCredential] = []

    func credential(id: String) async throws -> StoredCredential? {
        entries.first { $0.id == id }
    }

    func credentials() async throws -> [StoredCredential] {
        entries
    }

    func addCredential(_ credential: StoredCredential) async throws {
        entries.removeAll { $0.id == credential.id }
        entries.append(credential)
    }

    func removeCredential(id: String) async throws -> Bool {
        let originalCount = entries.count
        entries.removeAll { $0.id == id }
        return entries.count != originalCount
    }
}

private final class FakeDidStore: WalletDidStore, @unchecked Sendable {
    private var entries: [StoredDid] = []

    func did(id: String) async throws -> StoredDid? {
        entries.first { $0.id == id }
    }

    func dids() async throws -> [StoredDid] {
        entries
    }

    func addDid(_ did: StoredDid) async throws {
        entries.removeAll { $0.id == did.id }
        entries.append(did)
    }

    func removeDid(id: String) async throws -> Bool {
        let originalCount = entries.count
        entries.removeAll { $0.id == id }
        return entries.count != originalCount
    }
}

private extension Array {
    var single: Element? {
        count == 1 ? first : nil
    }
}

private func makeTestProximityCapabilities() -> ProximityCapabilities {
    let unavailable = ProximityTransportCapability(
        implemented: false,
        profilePermitted: true,
        runtime: .notChecked,
        selected: false
    )
    return ProximityCapabilities(
        profile: .iso180135Edition2DIS2026,
        session: .qr(),
        qrEngagement: ProximityTransportCapability(
            implemented: true,
            profilePermitted: true,
            runtime: .available,
            selected: true
        ),
        nfcEngagement: unavailable,
        bluetoothLowEnergy: ProximityTransportCapability(
            implemented: true,
            profilePermitted: true,
            runtime: .available,
            selected: true
        ),
        nfcRetrieval: unavailable,
        nfcV2Retrieval: unavailable,
        wifiAwareRetrieval: unavailable
    )
}

private final class FakeWalletCoreBridge: WalletCoreBridge, @unchecked Sendable {

    struct SubmitCall {
        let previewHandle: PresentationPreviewHandle
        let selectedCredentialOptions: [PresentationCredentialSelection]
        let selectedDisclosureOptions: [PresentationDisclosureSelection]?
        let did: String?
        let paymentConsentRevision: String?
    }

    struct RejectCall {
        let previewHandle: PresentationPreviewHandle
        let error: PresentationErrorCode?
        let errorDescription: String?
    }

    struct AnnexCPreviewCall {
        let parsedRequest: AnnexCParsedRequest
        let verifiedOrigin: String
        let selectedRegistryEntryIDs: [String]
    }

    struct AnnexCSubmitCall {
        let requestID: String
        let verifiedOrigin: String
        let deviceRequestBase64URL: String
        let encryptionInfoBase64URL: String
        let selectedCredentialOptions: [PresentationCredentialSelection]
    }

    var statusUpdates: AsyncThrowingStream<CredentialStatusSnapshot, Error> = AsyncThrowingStream { $0.finish() }
    var credentialStatuses: AsyncThrowingStream<CredentialStatusSnapshot, Error> { statusUpdates }
    var statusRefreshIDs: [String]?
    var statusRefreshForce = false
    var statusCloseCalls = 0
    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot {
        CredentialStatusSnapshot(evaluatedAt: Date(), credentials: [], refreshingCredentialIDs: [])
    }
    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult] {
        statusRefreshIDs = ids; statusRefreshForce = force; return []
    }
    func close() async throws { statusCloseCalls += 1 }

    var events: AsyncStream<WalletEvent>
    var error: WalletError?
    var keyUseAuthorizationPreflightResult: WalletKeyUseAuthorizationPreflight?
    var issuanceSessionResult = IssuanceOfferReview(
        id: "issuance-session-1",
        offer: IssuanceOfferPreview(
            grant: .preAuthorizedCode,
            issuer: .init(
                identifier: "https://issuer.example",
                metadataProvenance: .unsigned
            ),
            credentials: [],
            transactionCode: nil
        ),
        authorizationServer: "https://authorization.example", clientIDRequiredFor: ["identity"],
        holderBindingRequirements: [:], acceptedCredentials: nil
    )
    var issuanceOutcomeResult = IssuanceOutcome.stored(sessionID: IssuanceSessionID(rawValue: "issuance-session-1")!, stored: [])
    var credentialsResult: [Credential] = []
    var previewResult = try! PresentationPreviewResult.ready(
        PresentationPreview(
            previewHandle: try! PresentationPreviewHandle(value: "fake-presentation-preview"),
            request: .init(
                clientID: "https://verifier.example",
                requestAuthentication: .unauthenticated,
                nonce: "nonce-1",
                responseEncryption: .notRequired,
                responseURI: URL(string: "https://verifier.example/response")!
            ),
            credentialOptions: []
        )
    )
    var effectiveReview = ReviewedPresentationClaims(credentials: [])
    var effectiveReviewArguments: (PresentationPreviewHandle, [PresentationCredentialSelection], [PresentationDisclosureSelection]?, String?)?
    var submitResult = PresentationResult.acknowledged(verifierResponseJSON: "{}")
    var rejectResult = PresentationResult.acknowledged(verifierResponseJSON: "{}")
    var digitalCredentialCapabilitiesResult = DigitalCredentialCapabilities(
        platform: "unavailable",
        platformAvailable: false,
        minimumOSVersion: "iOS 26",
        registrationAvailable: false,
        capabilities: []
    )
    var annexCPreviewResult = AnnexCPresentationPreview(
        requestID: "request",
        verifiedOrigin: "https://verifier.example",
        parsedRequest: .init(documents: [], readerCertificateChains: []),
        credentialOptions: [],
        credentialRequirements: [],
        readerTrust: .untrusted(reason: "not configured")
    )
    var digitalCredentialResponseResult = DigitalCredentialResponse(protocolIdentifier: "org-iso-mdoc", dataJSON: "{}")
    var proximityCapabilitiesResult = makeTestProximityCapabilities()
    let proximitySession = FakeProximityPresentationSessionBridge()
    private(set) var proximityCapabilityCalls = 0
    private(set) var proximitySessionStarts = 0
    private(set) var issuanceRequests: [IssuanceRequest] = []
    private(set) var authorizationStartSessionIDs: [String] = []
    private(set) var preAuthorizedIssuanceCalls: [(sessionID: String, clientID: String?, transactionCode: String?)] = []
    private(set) var authorizationIssuanceCalls: [(String, URL)] = []
    private(set) var cancelledIssuanceSessionIDs: [String] = []
    private(set) var resumedDeferredCredentialIDs: [String] = []
    private(set) var credentialsCallCount = 0
    private(set) var deleteLocalDataCallCount = 0
    private(set) var deleteCredentialCalls: [String] = []
    var deleteCredentialResult = true
    private(set) var previewCalls: [URL] = []
    private(set) var submitCalls: [SubmitCall] = []
    private(set) var rejectCalls: [RejectCall] = []
    private(set) var annexCPreviewCalls: [AnnexCPreviewCall] = []
    private(set) var annexCSubmitCalls: [AnnexCSubmitCall] = []

    init(events: [WalletEvent] = []) {
        self.events = AsyncStream { continuation in
            for event in events {
                continuation.yield(event)
            }
            continuation.finish()
        }
    }

    func keyUseAuthorizationPreflight(
        keyType: WalletKeyType,
        policy: WalletKeyUseAuthorizationPolicy
    ) async throws -> WalletKeyUseAuthorizationPreflight {
        if let error {
            throw error
        }
        let timedMetadata: (WalletKeyUseAuthorizationReuseEnforcement?, WalletKeyUseAuthorizationReuseTimeoutValidation?)
        if case .biometricTimedReuse = policy {
            timedMetadata = (.providerProcess, .providerConfigurationOnly)
        } else {
            timedMetadata = (nil, nil)
        }
        return keyUseAuthorizationPreflightResult ?? .supported(
            effectivePolicy: policy,
            reuseEnforcement: timedMetadata.0,
            timeoutValidation: timedMetadata.1
        )
    }

    var authorizationSelections: [[IssuanceCredentialSelection]?] = []
    var preAuthorizedSelections: [[IssuanceCredentialSelection]?] = []
    var createdHolderKeyCounts: [Int] = []
    var discardedDeferredCredentialIDs: [String] = []
    var deferredCredentialsResult: [DeferredCredential] = []

    func createIssuanceHolderKeys(count: Int, keyType: WalletKeyType, didMethod: String?, policy: WalletKeyUseAuthorizationPolicy) async throws -> [IssuanceHolderBinding] {
        if let error { throw error }
        createdHolderKeyCounts.append(count)
        return (0..<count).map { IssuanceHolderBinding(keyID: "holder-\($0)") }
    }

    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState { .accepted }
    func recentIssuanceResults(sessionID: IssuanceSessionID) async throws -> [IssuanceReceipt] {
        if let error { throw error }
        return []
    }

    func listDeferredIssuance() async throws -> [DeferredCredential] {
        if let error { throw error }
        return deferredCredentialsResult
    }

    func startIssuance(request: IssuanceRequest) async throws -> IssuanceOfferReview {
        if let error {
            throw error
        }
        issuanceRequests.append(request)
        return issuanceSessionResult
    }

    func beginAuthorizationIssuance(sessionID: String, registration: IssuanceClientRegistration, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceAuthorization {
        if let error { throw error }
        authorizationStartSessionIDs.append(sessionID)
        authorizationSelections.append(credentials)
        return IssuanceAuthorization(
            url: URL(string: "https://issuer.example/authorize")!,
            state: "test-state",
            redirectURI: URL(string: "openid://")!,
            pkce: .init(codeChallenge: "test-challenge", codeChallengeMethod: "S256"),
            pushedAuthorizationRequestUsed: false
        )
    }

    func continuePreAuthorizedIssuance(sessionID: String, clientID: String?, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome {
        if let error { throw error }
        preAuthorizedIssuanceCalls.append((sessionID, clientID, transactionCode))
        preAuthorizedSelections.append(credentials)
        return issuanceOutcomeResult
    }

    func completeAuthorization(_ authorizationID: String, callback: URL) async throws -> IssuanceOutcome {
        if let error { throw error }
        authorizationIssuanceCalls.append((authorizationID, callback))
        return issuanceOutcomeResult
    }

    func pendingIssuanceSigning(id: IssuanceSessionID) async throws -> IssuanceSigningReview? { nil }
    func retryIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome { throw WalletError.invalidInput("Unexpected signing retry") }
    func declineIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome { throw WalletError.invalidInput("Unexpected signing decline") }

    func cancelIssuance(sessionID: String) async throws -> IssuanceOutcome {
        if let error { throw error }
        cancelledIssuanceSessionIDs.append(sessionID)
        return issuanceOutcomeResult
    }

    func discardDeferredIssuance(deferredCredentialID: String) async throws {
        if let error { throw error }
        discardedDeferredCredentialIDs.append(deferredCredentialID)
    }

    func resumeDeferredIssuance(deferredCredentialID: String) async throws -> IssuanceOutcome {
        if let error { throw error }
        resumedDeferredCredentialIDs.append(deferredCredentialID)
        return issuanceOutcomeResult
    }

    func credentialSummaries() async throws -> [CredentialSummary] { try await credentials().map(CredentialSummary.init) }
    func credential(id: String) async throws -> Credential? { try await credentials().first { $0.id == id } }

    func credentials() async throws -> [Credential] {
        if let error {
            throw error
        }

        credentialsCallCount += 1
        return credentialsResult
    }

    func deleteCredential(id: String) async throws -> Bool {
        if let error {
            throw error
        }

        deleteCredentialCalls.append(id)
        return deleteCredentialResult
    }

    func deleteLocalData() async throws {
        if let error {
            throw error
        }

        deleteLocalDataCallCount += 1
    }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        if let error {
            throw error
        }

        previewCalls.append(request)
        return previewResult
    }

    func retainPresentation(previewHandle: PresentationPreviewHandle, selection: PresentationSelection, did: String?, owner: Wallet) async throws -> PresentationReview {
        let claims = try await reviewPresentation(previewHandle: previewHandle, selection: selection, did: did)
        if let error { throw error }
        return PresentationReview(claims: claims, statuses: [], transactions: [], owner: owner) { [self] in
            try await submitPresentation(previewHandle: previewHandle, selection: selection, did: did, paymentConsentRevision: nil)
        }
    }
    func reviewPresentation(previewHandle: PresentationPreviewHandle, selection: PresentationSelection, did: String?) async throws -> ReviewedPresentationClaims {
        if let error { throw error }
        effectiveReviewArguments = (previewHandle, selection.credentials, selection.disclosures, did)
        return effectiveReview
    }
    func submitPresentation(
        previewHandle: PresentationPreviewHandle,
        selection: PresentationSelection,
        did: String?,
        paymentConsentRevision: String?
    ) async throws -> PresentationResult {
        if let error {
            throw error
        }

        submitCalls.append(
            .init(
                previewHandle: previewHandle,
                selectedCredentialOptions: selection.credentials,
                selectedDisclosureOptions: selection.disclosures,
                did: did,
                paymentConsentRevision: paymentConsentRevision
            )
        )
        return submitResult
    }

    func rejectPresentation(
        previewHandle: PresentationPreviewHandle,
        error: PresentationErrorCode?,
        errorDescription: String?
    ) async throws -> PresentationResult {
        if let failure = self.error {
            throw failure
        }

        rejectCalls.append(
            .init(
                previewHandle: previewHandle,
                error: error,
                errorDescription: errorDescription
            )
        )
        return rejectResult
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        if let error { throw error }
    }

    func proximityPresentationCapabilities(
        configuration: ProximityConfiguration
    ) async throws -> ProximityCapabilities {
        if let error { throw error }
        proximityCapabilityCalls += 1
        return proximityCapabilitiesResult
    }

    func startProximityPresentation(
        configuration: ProximityConfiguration
    ) async throws -> any ProximitySessionBridge {
        if let error { throw error }
        proximitySessionStarts += 1
        return proximitySession
    }

    var registrationResult: CredentialRegistrationResult = .projectionSaved(entryCount: 0, unavailableReason: nil)
    func refreshDigitalCredentialRegistration() async throws -> CredentialRegistrationResult { registrationResult }
    func withdrawDigitalCredentialRegistration() async throws -> CredentialRegistrationResult {
        .projectionSaved(entryCount: 0, unavailableReason: nil)
    }

    func digitalCredentialCapabilities() -> DigitalCredentialCapabilities {
        digitalCredentialCapabilitiesResult
    }

    var discardedAnnexCIDs = [String]()
    func discardAnnexCPreview(requestID: String) async throws {
        discardedAnnexCIDs.append(requestID)
    }

    func previewAnnexCPresentation(
        parsedRequest: AnnexCParsedRequest,
        verifiedOrigin: String,
        selectedRegistryEntryIDs: [String]
    ) async throws -> AnnexCPresentationPreview {
        if let error { throw error }
        annexCPreviewCalls.append(.init(
            parsedRequest: parsedRequest,
            verifiedOrigin: verifiedOrigin,
            selectedRegistryEntryIDs: selectedRegistryEntryIDs
        ))
        return annexCPreviewResult
    }

    func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse {
        if let error { throw error }
        annexCSubmitCalls.append(.init(
            requestID: submission.requestID,
            verifiedOrigin: submission.verifiedOrigin,
            deviceRequestBase64URL: submission.deviceRequestBase64URL,
            encryptionInfoBase64URL: submission.encryptionInfoBase64URL,
            selectedCredentialOptions: submission.selectedCredentialOptions
        ))
        return digitalCredentialResponseResult
    }
}

private final class FakeProximityPresentationSessionBridge: ProximitySessionBridge, @unchecked Sendable {
    let systemPresentationActive = false
    lazy var states = AsyncStream<ProximityState> { [unowned self] continuation in
        continuation.yield(.checkingPrerequisites(capabilities))
        continuation.finish()
    }
    var capabilities = makeTestProximityCapabilities()
    private(set) var dispatches: [ProximityAction] = []
    private(set) var closeCalls = 0
    private(set) var presentNfcCalls = 0

    func presentNfc() async { presentNfcCalls += 1 }

    func dispatchStatusReviewed(_ action: ProximityAction, reviewedStatus: [String: String]) async throws -> ProximityActionResult {
        throw WalletError.internalFailure("Fixture does not support reviewed approval")
    }
    func dispatch(_ action: ProximityAction) async throws -> ProximityActionResult {
        dispatches.append(action)
        return .accepted
    }

    var cleanup: @Sendable () async -> Void = {}
    private(set) var cleanupFinished = false
    func close() async {
        closeCalls += 1
        await cleanup()
        cleanupFinished = true
    }
}

private let testVerifierMetadata = VerifierMetadata(
    display: MetadataDisplay(
        name: "Example Verifier",
        locale: "en",
        logoURI: nil,
        logoAltText: nil
    ),
    clientURI: "https://verifier.example",
    policyURI: "https://verifier.example/privacy",
    termsOfServiceURI: "https://verifier.example/terms"
)

private struct TerminalProximityStreamBridge: ProximitySessionBridge {
    let systemPresentationActive = false
    let states: AsyncStream<ProximityState>
    let continuation: AsyncStream<ProximityState>.Continuation
    init() {
        let pair = AsyncStream<ProximityState>.makeStream()
        states = pair.stream
        continuation = pair.continuation
    }
    func dispatchStatusReviewed(_ action: ProximityAction, reviewedStatus: [String: String]) async throws -> ProximityActionResult {
        throw WalletError.internalFailure("Fixture does not support reviewed approval")
    }
    func dispatch(_ action: ProximityAction) async throws -> ProximityActionResult { .accepted }
    func close() async { continuation.finish() }
    func presentNfc() async {}
}

private struct DisplayOnlySharingPlanBridge: ProximitySharingPlanBridge {
    var isExpired: Bool { false }
    func approveStatusReviewed(_ submission: ProximitySubmission, reviewedStatus: [String: String]) throws -> ProximityPreparationResult {
        throw WalletError.internalFailure("Display fixture does not support reviewed approval")
    }
    func approve(_ submission: ProximitySubmission) throws -> ProximityPreparationResult {
        .rejected(.init(category: .policy, code: "display_fixture", message: "Display fixture only", recovery: .none))
    }
}
