import Foundation

func parseWalletISO8601Date(_ value: String) -> Date? {
    let formatter = ISO8601DateFormatter()
    if let date = formatter.date(from: value) {
        return date
    }

    formatter.formatOptions.insert(.withFractionalSeconds)
    return formatter.date(from: value)
}

#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

final class KMPWalletCoreBridge: WalletCoreBridge, @unchecked Sendable {
    let bridge: WalletSdkBridge
    var signingIdentityCore: any SigningIdentityCore { KMPSigningIdentityCore(bridge: bridge) }
    private let nfcHost = IOSNfcHostPlatformAdapter()

    init(bridge: WalletSdkBridge) { self.bridge = bridge }

    init(configuration: WalletConfiguration) async throws {
        WalletCoreRuntime.initializeIfNeeded()
        let factory: WalletSdkBridgeFactory
        if let source = configuration.walletProviderSource {
            guard configuration.walletProvider == nil else {
                throw WalletError.invalidInput("Supply one wallet provider configuration source")
            }
            factory = WalletSdkBridgeFactory(nfcHostPlatformAdapter: nfcHost, providerSource: KMPProviderSource(source))
        } else {
            factory = WalletSdkBridgeFactory(nfcHostPlatformAdapter: nfcHost)
        }
        let result = try await factory.create(configuration: configuration.toKMPConfiguration())
        self.bridge = try Self.successValue(result, as: WalletSdkBridge.self, operation: "create wallet bridge")
        if let provider = configuration.keyAttestationProvider {
            let attached = try await bridge.attachKeyAttestationProviderResolver(
                resolver: KMPKeyAttestationProviderResolverAdapter(resolver: provider)
            )
            _ = try Self.successAnyValue(attached, operation: "attach key attestation provider")
        }
    }

    var events: AsyncStream<WalletEvent> {
        AsyncStream { continuation in
            let task = Task { [self] in
                let flow = SkieSwiftFlow<MobileWalletEvent>(
                    SkieKotlinFlow(bridge.events)
                )

                for await event in flow {
                    continuation.yield(event.toSwiftEvent())
                }

                continuation.finish()
            }

            continuation.onTermination = { _ in
                task.cancel()
            }
        }
    }



    func keyUseAuthorizationPreflight(
        keyType: WalletKeyType,
        policy: WalletKeyUseAuthorizationPolicy
    ) async throws -> WalletKeyUseAuthorizationPreflight {
        let result = try await bridge.keyUseAuthorizationPreflight(
            keyType: keyType.toKMPKeyType(),
            policy: policy.toKMPAuthorizationPolicy()
        )
        let value = try Self.successValue(
            result,
            as: WalletBridgeKeyPreflight.self,
            operation: "key authorization preflight"
        )
        switch (value.supported, value.effectivePolicy, value.reuseEnforcement, value.timeoutValidation, value.failure) {
        case (true, let policy?, let reuseEnforcement?, let timeoutValidation?, nil):
            guard (policy.timeoutSeconds?.intValue ?? 0) > 0 else {
                throw WalletError.internalFailure("Invalid timed key authorization preflight result")
            }
            return .supported(
                effectivePolicy: policy.toSwiftAuthorizationPolicy(),
                reuseEnforcement: reuseEnforcement.toSwiftAuthorizationReuseEnforcement(),
                timeoutValidation: timeoutValidation.toSwiftAuthorizationTimeoutValidation()
            )
        case (true, let policy?, nil, nil, nil):
            guard (policy.timeoutSeconds?.intValue ?? 0) == 0 else {
                throw WalletError.internalFailure("Timed key authorization preflight lacks timeout metadata")
            }
            return .supported(
                effectivePolicy: policy.toSwiftAuthorizationPolicy(),
                reuseEnforcement: nil,
                timeoutValidation: nil
            )
        case (false, nil, nil, nil, let failure?): return .unsupported(failure.toSwiftAuthorizationUnsupportedReason())
        default: throw WalletError.internalFailure("Invalid key authorization preflight result")
        }
    }

    func createIssuanceHolderKeys(count: Int, keyType: WalletKeyType, didMethod: String?, policy: WalletKeyUseAuthorizationPolicy) async throws -> [IssuanceHolderBinding] {
        guard let count = Int32(exactly: count), count > 0 else { throw WalletError.invalidInput("Holder key count must be a positive 32-bit integer") }
        let result = try await bridge.createIssuanceHolderKeys(count: count, keyType: keyType.toKMPKeyType(),
            didMethod: didMethod, keyUseAuthorizationPolicy: policy.toKMPAuthorizationPolicy())
        return swiftArray(try Self.successAnyValue(result, operation: "create issuance holder keys"), of: MobileWalletHolderBinding.self)
            .map { IssuanceHolderBinding(keyID: $0.keyId, did: $0.did) }
    }

    func listDeferredIssuance() async throws -> [DeferredCredential] {
        let result = try await bridge.listDeferredIssuance()
        return swiftArray(try Self.successAnyValue(result, operation: "list deferred issuance"),
            of: Waltid_openid4vc_walletWalletIssuanceContinuation.self).map { $0.toSwiftDeferredCredential() }
    }

    func startIssuance(request: IssuanceRequest) async throws -> IssuanceSession {
        let result = try await bridge.startIssuance(
            request: MobileWalletIssuanceRequest(
                offer: MobileWalletCredentialOfferUri(value: request.offer.absoluteString),
                clientId: request.clientID,
                redirectUri: request.redirectURI.absoluteString,
                keyId: request.keyID,
                did: request.did,
                keyPolicy: request.keyPolicy.toKMPSigningIdentityPolicy()
            )
        )
        let value = try Self.successValue(
            result,
            as: Waltid_openid4vc_walletWalletIssuanceBatchSession.self,
            operation: "start issuance"
        )
        return try value.toSwiftIssuanceSession()
    }

    func issuanceReviewState(sessionID: String) async throws -> IssuanceReviewState {
        let result = try await bridge.issuanceReviewState(sessionId: sessionID)
        let state = try Self.successValue(result, as: Waltid_openid4vc_walletWalletIssuanceReviewState.self,
            operation: "read issuance review state")
        switch state {
        case .editable: return .editable
        case .accepted: return .accepted
        default: return .unavailable
        }
    }

    func beginAuthorizationIssuance(sessionID: String, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceAuthorization {
        let result = try await bridge.beginAuthorizationIssuance(sessionId: sessionID, credentials: try credentials?.map { try $0.toKMPSelection() })
        let value = try Self.successValue(
            result,
            as: Waltid_openid4vc_walletWalletIssuanceAuthorization.self,
            operation: "begin authorization issuance"
        )
        return try value.toSwiftIssuanceAuthorization()
    }

    func continuePreAuthorizedIssuance(
        sessionID: String,
        transactionCode: String?,
        credentials: [IssuanceCredentialSelection]?
    ) async throws -> IssuanceOutcome {
        let result = try await bridge.continuePreAuthorizedIssuance(
            sessionId: sessionID,
            transactionCode: transactionCode,
            credentials: try credentials?.map { try $0.toKMPSelection() }
        )
        return try Self.issuanceOutcome(result, operation: "continue pre-authorized issuance")
    }

    func continueAuthorizationIssuance(
        sessionID: String,
        callbackURI: URL
    ) async throws -> IssuanceOutcome {
        let result = try await bridge.continueAuthorizationIssuance(
            sessionId: sessionID,
            callbackUri: callbackURI.absoluteString
        )
        return try Self.issuanceOutcome(result, operation: "continue authorization issuance")
    }

    func retryIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome {
        let result = try await bridge.retryIssuanceSigning(sessionId: sessionID)
        return try Self.issuanceOutcome(result, operation: "retry issuance signing")
    }
    func declineIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome {
        let result = try await bridge.declineIssuanceSigning(sessionId: sessionID)
        return try Self.issuanceOutcome(result, operation: "decline issuance signing")
    }

    func cancelIssuance(sessionID: String) async throws -> IssuanceOutcome {
        let result = try await bridge.cancelIssuance(sessionId: sessionID)
        return try Self.issuanceOutcome(result, operation: "cancel issuance")
    }

    func rejectIssuedCredential(
        notificationID: String,
        accessToken: String,
        credentialIssuerBaseURL: URL?,
        notificationEndpoint: URL?,
        eventDescription: String?
    ) async throws {
        let result = try await bridge.rejectIssuedCredential(
            notificationId: notificationID,
            accessToken: accessToken,
            credentialIssuerBaseUrl: credentialIssuerBaseURL?.absoluteString,
            notificationEndpoint: notificationEndpoint?.absoluteString,
            eventDescription: eventDescription
        )
        _ = try Self.successAnyValue(result, operation: "reject issued credential")
    }

    func resumeDeferredIssuance(deferredCredentialID: String) async throws -> IssuanceOutcome {
        let result = try await bridge.resumeDeferredIssuance(deferredCredentialId: deferredCredentialID)
        return try Self.issuanceOutcome(result, operation: "resume deferred issuance")
    }

    var credentialStatuses: AsyncThrowingStream<CredentialStatusSnapshot, Error> {
        AsyncThrowingStream(bufferingPolicy: .bufferingNewest(1)) { continuation in
            let task = Task { [self] in
                let flow = SkieSwiftFlow<WalletBridgeCredentialStatusUpdate>(SkieKotlinFlow(bridge.credentialStatuses))
                do {
                    for await update in flow {
                        switch update {
                        case let value as WalletBridgeCredentialStatusUpdateSnapshot:
                            continuation.yield(try decodeCredentialStatusSnapshot(value.snapshotJson))
                        case let failure as WalletBridgeCredentialStatusUpdateFailure:
                            throw failure.error.toSwiftWalletError()
                        default: throw WalletError.internalFailure("Unknown credential status update")
                        }
                    }
                    continuation.finish()
                } catch { continuation.finish(throwing: error) }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func credentialStatusMaintenanceEnrollment() async throws -> CredentialStatusMaintenanceEnrollment? {
        try Self.maintenanceEnrollment(await bridge.credentialStatusMaintenanceEnrollment())
    }

    func setCredentialStatusMaintenance(_ preference: CredentialStatusMaintenancePreference) async throws -> CredentialStatusMaintenanceEnrollment? {
        try Self.maintenanceEnrollment(await bridge.setCredentialStatusMaintenance(preference: preference.rawValue))
    }

    func reconcileCredentialStatusMaintenance(automaticChecks: Bool, resumePaused: Bool) async throws -> CredentialStatusMaintenanceEnrollment? {
        try Self.maintenanceEnrollment(await bridge.reconcileCredentialStatusMaintenance(
            automaticChecks: automaticChecks, resumePaused: resumePaused
        ))
    }

    func invalidateCredentialStatusSnapshot() async throws {
        _ = try Self.successAnyValue(try await bridge.invalidateCredentialStatusSnapshot(), operation: "reload local credential status")
    }

    func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws {
        _ = try Self.successAnyValue(try await bridge.acknowledgeCredentialStatusNotice(credentialId: credentialID, version: version),
            operation: "acknowledge credential status notice")
    }

    private static func maintenanceEnrollment(
        _ result: any WalletBridgeResult
    ) throws -> CredentialStatusMaintenanceEnrollment? {
        let value = try successValue(result, as: WalletBridgeStatusMaintenanceEnrollment.self, operation: "credential status enrollment")
        guard let raw = value.preference else { return nil }
        guard let preference = CredentialStatusMaintenancePreference(rawValue: raw) else {
            throw WalletError.internalFailure("Unexpected credential status enrollment")
        }
        return CredentialStatusMaintenanceEnrollment(preference: preference, binding: value.binding)
    }

    static func refreshDueStatusesForExistingWallet(
        binding: String, crossProcessAccess: WalletCrossProcessAccess?, maxItems: Int32, timeoutMilliseconds: Int64
    ) async throws -> CredentialStatusMaintenanceResult {
        WalletCoreRuntime.initializeIfNeeded()
        let result = try await WalletStatusMaintenanceBridge.shared.refresh(
            binding: binding, appGroupIdentifier: crossProcessAccess?.appGroupIdentifier,
            keychainAccessGroup: crossProcessAccess?.keychainAccessGroup, maxItems: maxItems,
            timeoutMilliseconds: timeoutMilliseconds
        )
        let value = try successValue(result, as: WalletBridgeStatusMaintenanceResult.self, operation: "background credential status check")
        switch value.outcome {
        case "FINISHED": return .finished(checked: Int(value.checked), unchanged: Int(value.unchanged),
            remaining: Int(value.remaining), hasNewNotice: value.hasNewNotice)
        case "DEFERRED": return .deferred
        case "INELIGIBLE": return .ineligible
        default: throw WalletError.internalFailure("Unexpected credential status maintenance result")
        }
    }

    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot {
        let result = try await bridge.credentialStatusSnapshot()
        guard let json = try Self.successAnyValue(result, operation: "read credential status") as? String else {
            throw WalletError.internalFailure("Unexpected credential status result")
        }
        return try decodeCredentialStatusSnapshot(json)
    }

    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult] {
        let result = try await bridge.refreshCredentialStatuses(credentialIds: ids, force: force)
        guard let json = try Self.successAnyValue(result, operation: "check credential status") as? String else {
            throw WalletError.internalFailure("Unexpected credential status refresh result")
        }
        return try decodeCredentialStatus([CredentialStatusRefreshResult].self, json: json)
    }

    func close() async throws {
        _ = try Self.successAnyValue(try await bridge.close(), operation: "close wallet")
    }

    func credentials() async throws -> [Credential] {
        let result = try await bridge.credentialReads()
        let value = try Self.successAnyValue(result, operation: "list credentials")
        let reads: [WalletBridgeCredentialRead]
        if let values = value as? [WalletBridgeCredentialRead] { reads = values }
        else if let values = value as? NSArray {
            reads = values.compactMap { $0 as? WalletBridgeCredentialRead }
            guard reads.count == values.count else { throw WalletError.internalFailure("Invalid credential read result") }
        } else { throw WalletError.internalFailure("Unexpected credentials result type") }
        return reads.map { $0.toSwiftCredential() }
    }

    func credentialSummaries() async throws -> [CredentialSummary] {
        let result = try await bridge.credentialSummaries()
        guard let rows = try Self.successAnyValue(result, operation: "list credential summaries") as? [WalletBridgeCredentialSummary] else {
            throw WalletError.internalFailure("Unexpected credential inventory result")
        }
        return rows.map { row in
            CredentialSummary(id: row.id, format: row.format, issuer: row.issuer, subject: row.subject, label: row.label,
                              addedAt: row.addedAt.flatMap(parseWalletISO8601Date), typeMetadataJSON: row.typeMetadataJson,
                              metadataJSON: row.metadataJson)
        }
    }

    func credential(id: String) async throws -> Credential? {
        let result = try await bridge.credentialRead(credentialId: id)
        guard let value = try Self.successOptionalValue(result, operation: "read credential") else { return nil }
        guard let read = value as? WalletBridgeCredentialRead else {
            throw WalletError.internalFailure("Unexpected credential detail result")
        }
        return read.toSwiftCredential()
    }

    func deleteCredential(id: String) async throws -> Bool {
        let result = try await bridge.deleteCredential(credentialId: id)
        return try Self.boolValue(result, operation: "delete credential")
    }

    private static func boolValue(_ result: any WalletBridgeResult, operation: String) throws -> Bool {
        let value = try successAnyValue(result, operation: operation)
        if let flag = value as? KotlinBoolean {
            return flag.boolValue
        }
        if let flag = value as? Bool {
            return flag
        }
        throw WalletError.internalFailure("Unexpected \(operation) result type: \(type(of: value))")
    }

    func deleteLocalData() async throws {
        let result = try await bridge.deleteWallet()
        _ = try Self.successAnyValue(result, operation: "delete local wallet data")
    }

    func present(request: URL, did: String?, runPolicies: Bool?) async throws -> PresentationResult {
        let result = try await bridge.present(
            requestUrl: request.absoluteString,
            did: did,
            runPolicies: runPolicies.map { KotlinBoolean(bool: $0) }
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletPresentationResult.self,
            operation: "present credentials"
        )

        return try value.toSwiftPresentationResult()
    }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        let result = try await bridge.previewPresentation(requestUrl: request.absoluteString)
        let value = try Self.successValue(
            result,
            as: MobileWalletPresentationPreviewResult.self,
            operation: "preview presentation"
        )

        return try value.toSwiftPreviewResult()
    }

    func previewPresentationForClaimReview(request: URL) async throws -> PresentationPreviewResult {
        let result = try await bridge.previewPresentationForClaimReview(requestUrl: request.absoluteString)
        let value = try Self.successValue(result, as: MobileWalletPresentationPreviewResult.self, operation: "preview presentation")
        return try value.toSwiftPreviewResult()
    }

    func reviewPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]?,
        did: String?
    ) async throws -> PreparedPresentationReview {
        let result = try await bridge.reviewPresentation(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value),
            selectedCredentialOptions: selectedCredentialOptions.map { MobileWalletPresentationCredentialSelection(queryId: $0.queryID, credentialId: $0.credentialID) },
            selectedDisclosureOptions: selectedDisclosureOptions?.map { MobileWalletPresentationDisclosureSelection(queryId: $0.queryID, credentialId: $0.credentialID, path: $0.path) },
            did: did)
        let value = try Self.successValue(result, as: MobileWalletPreparedPresentationReview.self, operation: "review presentation")
        return PreparedPresentationReview(credentials: value.credentials.map { claim in
            PresentationCredentialClaims(queryID: claim.queryId, credentialID: claim.credentialId, format: claim.format,
                claimsJSON: claim.claimsJson, wholeCredential: claim.wholeCredential, locations: claim.locations.map {
                    PresentationClaimLocation(sourcePathJSON: $0.sourcePathJson, receivedPathJSON: $0.receivedPathJson,
                        sharedBy: $0.sharedBy, alwaysCarried: $0.alwaysCarried, isBinary: $0.isBinary)
                })
        })
    }

    func preparePaymentConsent(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]?,
        did: String?
    ) async throws -> PaymentConsent? {
        let result = try await bridge.preparePaymentConsent(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value),
            selectedCredentialOptions: selectedCredentialOptions.map { MobileWalletPresentationCredentialSelection(queryId: $0.queryID, credentialId: $0.credentialID) },
            selectedDisclosureOptions: selectedDisclosureOptions?.map { MobileWalletPresentationDisclosureSelection(queryId: $0.queryID, credentialId: $0.credentialID, path: $0.path) },
            did: did
        )
        return try Self.successValue(result, as: WalletBridgePaymentConsentPreparation.self, operation: "prepare payment consent")
            .consent?.toSwiftPaymentConsent()
    }

    func submitStatusReviewedPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]?,
        reviewedStatus: [String: String],
        did: String?,
        runPolicies: Bool?,
        paymentConsentRevision: String?
    ) async throws -> PresentationResult {
        let result = try await bridge.submitStatusReviewedPresentation(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value),
            selectedCredentialOptions: selectedCredentialOptions.map {
                MobileWalletPresentationCredentialSelection(
                    queryId: $0.queryID,
                    credentialId: $0.credentialID
                )
            },
            selectedDisclosureOptions: selectedDisclosureOptions?.map {
                MobileWalletPresentationDisclosureSelection(
                    queryId: $0.queryID,
                    credentialId: $0.credentialID,
                    path: $0.path
                )
            },
            reviewedStatus: reviewedStatus,
            did: did,
            runPolicies: runPolicies.map { KotlinBoolean(bool: $0) },
            paymentConsentRevision: paymentConsentRevision
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletPresentationResult.self,
            operation: "submit presentation"
        )

        return try value.toSwiftPresentationResult()
    }

    func submitPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]?,
        did: String?,
        runPolicies: Bool?,
        paymentConsentRevision: String?
    ) async throws -> PresentationResult {
        let result = try await bridge.submitPresentation(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value),
            selectedCredentialOptions: selectedCredentialOptions.map {
                MobileWalletPresentationCredentialSelection(
                    queryId: $0.queryID,
                    credentialId: $0.credentialID
                )
            },
            selectedDisclosureOptions: selectedDisclosureOptions?.map {
                MobileWalletPresentationDisclosureSelection(
                    queryId: $0.queryID,
                    credentialId: $0.credentialID,
                    path: $0.path
                )
            },
            did: did,
            runPolicies: runPolicies.map { KotlinBoolean(bool: $0) },
            paymentConsentRevision: paymentConsentRevision
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletPresentationResult.self,
            operation: "submit presentation"
        )

        return try value.toSwiftPresentationResult()
    }

    func rejectPresentation(
        previewHandle: PresentationPreviewHandle,
        error: PresentationErrorCode?,
        errorDescription: String?
    ) async throws -> PresentationResult {
        let result = try await bridge.rejectPresentation(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value),
            errorCode: error?.toKMPErrorCode(),
            errorDescription: errorDescription
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletPresentationResult.self,
            operation: "reject presentation"
        )

        return try value.toSwiftPresentationResult()
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        let result = try await bridge.discardPresentationPreview(
            previewHandle: MobileWalletPresentationPreviewHandle(value: previewHandle.value)
        )
        _ = try Self.successAnyValue(result, operation: "discard presentation preview")
    }

    func proximityPresentationCapabilities(
        configuration: ProximityConfiguration
    ) async throws -> ProximityCapabilities {
        let result = try await bridge.proximityPresentationCapabilities(
            configuration: configuration.toKMPConfiguration()
        )
        return try Self.successValue(
            result,
            as: WalletCore.ProximityCapabilities.self,
            operation: "check proximity presentation capabilities"
        ).toSwiftCapabilities()
    }

    func startProximityPresentation(
        configuration: ProximityConfiguration
    ) async throws -> any ProximitySessionBridge {
        let result = try await bridge.startProximityPresentation(
            configuration: configuration.toKMPConfiguration()
        )
        let session = try Self.successValue(
            result,
            as: WalletCore.ProximitySession.self,
            operation: "start proximity presentation"
        )
        return KMPProximityPresentationSessionBridge(session: session, nfcHost: nfcHost)
    }

    func digitalCredentialCapabilities() -> DigitalCredentialCapabilities {
        bridge.digitalCredentialCapabilities().toSwiftCapabilities()
    }

    func previewAnnexCPresentation(
        parsedRequest: AnnexCParsedRequest,
        verifiedOrigin: String,
        selectedRegistryEntryIDs: [String]
    ) async throws -> AnnexCPresentationPreview {
        let result = try await bridge.previewAnnexCPresentation(
            request: MobileWalletAnnexCRequest(
                parsedRequest: parsedRequest.toKMPParsedRequest(),
                verifiedOrigin: verifiedOrigin,
                selectedRegistryEntryIds: selectedRegistryEntryIDs,
                deviceRequestBase64Url: nil,
                encryptionInfoBase64Url: nil
            )
        )
        return try Self.successValue(
            result,
            as: MobileWalletAnnexCPreview.self,
            operation: "preview Annex C presentation"
        ).toSwiftPreview()
    }

    func submitStatusReviewedAnnexCPresentation(
        reviewedStatus: [String: String],
        requestID: String,
        verifiedOrigin: String,
        deviceRequestBase64URL: String,
        encryptionInfoBase64URL: String,
        selectedCredentialOptions: [PresentationCredentialSelection]
    ) async throws -> DigitalCredentialResponse {
        let result = try await bridge.submitStatusReviewedAnnexCPresentation(
            submission: MobileWalletAnnexCSubmission(
                requestId: requestID,
                verifiedOrigin: verifiedOrigin,
                deviceRequestBase64Url: deviceRequestBase64URL,
                encryptionInfoBase64Url: encryptionInfoBase64URL,
                selectedCredentialOptions: selectedCredentialOptions.map {
                    MobileWalletPresentationCredentialSelection(
                        queryId: $0.queryID,
                        credentialId: $0.credentialID
                    )
                }
            ),
            reviewedStatus: reviewedStatus
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletDigitalCredentialResponse.self,
            operation: "submit Annex C presentation"
        )
        return DigitalCredentialResponse(protocolIdentifier: value.protocol, dataJSON: value.dataJson)
    }

    func submitAnnexCPresentation(
        requestID: String,
        verifiedOrigin: String,
        deviceRequestBase64URL: String,
        encryptionInfoBase64URL: String,
        selectedCredentialOptions: [PresentationCredentialSelection]
    ) async throws -> DigitalCredentialResponse {
        let result = try await bridge.submitAnnexCPresentation(
            submission: MobileWalletAnnexCSubmission(
                requestId: requestID,
                verifiedOrigin: verifiedOrigin,
                deviceRequestBase64Url: deviceRequestBase64URL,
                encryptionInfoBase64Url: encryptionInfoBase64URL,
                selectedCredentialOptions: selectedCredentialOptions.map {
                    MobileWalletPresentationCredentialSelection(
                        queryId: $0.queryID,
                        credentialId: $0.credentialID
                    )
                }
            )
        )
        let value = try Self.successValue(
            result,
            as: MobileWalletDigitalCredentialResponse.self,
            operation: "submit Annex C presentation"
        )
        return DigitalCredentialResponse(protocolIdentifier: value.protocol, dataJSON: value.dataJson)
    }

    static func successValue<T>(
        _ result: any WalletBridgeResult,
        as type: T.Type,
        operation: String
    ) throws -> T {
        let value = try successAnyValue(result, operation: operation)
        guard let typedValue = value as? T else {
            throw WalletError.internalFailure(
                "Unexpected \(operation) result type: \(Swift.type(of: value))"
            )
        }

        return typedValue
    }

    private static func issuanceOutcome(
        _ result: any WalletBridgeResult,
        operation: String
    ) throws -> IssuanceOutcome {
        let value = try successAnyValue(result, operation: operation)
        guard let outcome = value as? any Waltid_openid4vc_walletWalletIssuanceOutcome else {
            throw WalletError.internalFailure("Unexpected \(operation) result type: \(type(of: value))")
        }
        return try outcome.toSwiftIssuanceOutcome()
    }

    private static func successAnyValue(
        _ result: any WalletBridgeResult,
        operation: String
    ) throws -> Any {
        guard let value = try successOptionalValue(result, operation: operation) else {
            throw WalletError.internalFailure("Wallet bridge returned an empty \(operation) result.")
        }
        return value
    }

    private static func successOptionalValue(_ result: any WalletBridgeResult, operation: String) throws -> Any? {
        if let failure = result as? WalletBridgeResultFailure {
            throw failure.error.toSwiftWalletError()
        }
        guard let success = result as? WalletBridgeResultSuccess<AnyObject> else {
            throw WalletError.internalFailure("Unexpected \(operation) result wrapper: \(type(of: result))")
        }
        return success.value
    }
}

private protocol KMPBackedProximityReaderTrustEvaluator {
    var kmpReaderTrustEvaluator: any WalletCore.ProximityReaderTrustEvaluator { get }
}

extension ProximityConfiguration {
    func toKMPConfiguration() -> WalletCore.ProximityConfiguration {
        WalletCore.ProximityConfiguration(
            profile: profile.toKMPProfile(),
            session: session.toKMPConfiguration(),
            readerPolicy: readerPolicy.toKMPPolicy(),
            deviceAuthenticationPolicy: deviceAuthenticationPolicy.toKMPPolicy(),
            readerTrustEvaluator: readerTrustEvaluator.map { evaluator in
                (evaluator as? any KMPBackedProximityReaderTrustEvaluator)?.kmpReaderTrustEvaluator ??
                    KMPProximityReaderTrustEvaluatorAdapter(evaluator: evaluator)
            } ?? WalletCore.UnconfiguredProximityReaderTrustEvaluator.shared,
            credentialStatusEvaluator: credentialStatusEvaluator.map {
                KMPProximityCredentialStatusEvaluatorAdapter(evaluator: $0)
            } ?? WalletCore.UnconfiguredProximityCredentialStatusEvaluator.shared,
            applicationProfiles: WalletCore.ProximityApplicationProfileRegistry(
                profiles: applicationProfiles.map(KMPProximityApplicationProfileAdapter.init)
            ),
            maximumMessageBytes: Int32(maximumMessageBytes),
            approval: approval.toKMPApproval()
        )
    }
}

private extension ProximityApproval {
    func toKMPApproval() -> any WalletCore.ProximityApproval {
        switch self {
        case .askEachTime: return WalletCore.ProximityApprovalAskEachTime.shared
        case .prepareBeforeSharing: return WalletCore.ProximityApprovalPrepareBeforeSharing.shared
        case .prepared(let sharing):
            guard let bridge = sharing.bridge as? KMPPreparedSharingBridge else {
                preconditionFailure("Prepared sharing must be issued by this wallet SDK")
            }
            return WalletCore.ProximityApprovalPrepared(sharing: bridge.sharing)
        }
    }
}

private final class KMPSharingPlanBridge: ProximitySharingPlanBridge, @unchecked Sendable {
    let plan: WalletCore.ProximitySharingPlan
    init(_ plan: WalletCore.ProximitySharingPlan) { self.plan = plan }
    var isExpired: Bool { plan.isExpired }

    func approveStatusReviewed(_ submission: ProximitySubmission, reviewedStatus: [String: String]) throws -> ProximityPreparationResult {
        switch onEnum(of: plan.approveStatusReviewed(submission: submission.toKMPSubmission(), reviewedStatus: reviewedStatus)) {
        case .prepared(let value): return .prepared(try value.sharing.toSwiftPreparedSharing())
        case .rejected(let value): return .rejected(value.error.toSwiftError())
        }
    }

    func approve(_ submission: ProximitySubmission) throws -> ProximityPreparationResult {
        switch onEnum(of: plan.approve(submission: submission.toKMPSubmission())) {
        case .prepared(let value): return .prepared(try value.sharing.toSwiftPreparedSharing())
        case .rejected(let value): return .rejected(value.error.toSwiftError())
        }
    }
}

private final class KMPPreparedSharingBridge: ProximityPreparedSharingBridge, @unchecked Sendable {
    let sharing: WalletCore.ProximityPreparedSharing
    init(_ sharing: WalletCore.ProximityPreparedSharing) { self.sharing = sharing }
    var remainingSeconds: Int { Int(sharing.remainingSeconds) }
    func revoke() async { try? await sharing.revoke() }
}

private extension WalletCore.ProximitySharingPlan {
    func toSwiftSharingPlan() throws -> ProximitySharingPlan {
        .init(review: try review.toSwiftReview(), expiresAt: expiresAt.toDate(),
              readerCertificateSHA256: readerCertificateSha256, bridge: KMPSharingPlanBridge(self))
    }
}

private extension WalletCore.ProximityPreparedSharing {
    func toSwiftPreparedSharing() throws -> ProximityPreparedSharing {
        .init(review: try review.toSwiftReview(), submission: try submission.toSwiftSubmission(),
              expiresAt: expiresAt.toDate(), bridge: KMPPreparedSharingBridge(self))
    }
}

private extension WalletCore.ProximitySharingReceipt {
    func toSwiftReceipt() throws -> ProximitySharingReceipt {
        .init(review: try review.toSwiftReview(), submission: try submission.toSwiftSubmission(),
              approvalTiming: approvalTiming == .beforeConnection ? .beforeConnection : .duringConnection,
              completedAt: completedAt.toDate())
    }
}

private extension ProximitySubmission {
    func toKMPSubmission() -> WalletCore.ProximitySubmission {
        .init(documents: documents.map { document in
            WalletCore.ProximityDocumentSubmission(requestIndex: Int32(document.requestIndex), credentialId: document.credentialID,
                disclosedElements: Set(document.disclosedElements.map {
                    WalletCore.ProximityElementReference(namespace: $0.namespace, elementIdentifier: $0.elementIdentifier)
                }))
        }, continueAfterResponse: continueAfterResponse)
    }
}

extension WalletCore.ProximitySubmission {
    func toSwiftSubmission() throws -> ProximitySubmission {
        try .init(documents: swiftArray(documents, of: WalletCore.ProximityDocumentSubmission.self).map { document in
            try ProximityDocumentSubmission(requestIndex: Int(document.requestIndex), credentialID: document.credentialId,
                disclosedElements: Set(try swiftSet(document.disclosedElements, of: WalletCore.ProximityElementReference.self).map {
                    try ProximityElementReference(namespace: $0.namespace, elementIdentifier: $0.elementIdentifier)
                }))
        }, continueAfterResponse: continueAfterResponse)
    }
}

/// Swift-native facade for the shared ISO reader-certificate and RICAL trust evaluator.
public final class ProximityConfiguredReaderTrustEvaluator:
    ProximityReaderTrustEvaluator,
    KMPBackedProximityReaderTrustEvaluator,
    @unchecked Sendable {
    private let evaluator: WalletCore.ProximityConfiguredReaderTrustEvaluator

    public init(configuration: ProximityReaderTrustConfiguration) {
        WalletCoreRuntime.initializeIfNeeded()
        evaluator = WalletCore.ProximityConfiguredReaderTrustEvaluator(
            configuration: configuration.toKMPConfiguration()
        )
    }

    fileprivate var kmpReaderTrustEvaluator: any WalletCore.ProximityReaderTrustEvaluator {
        evaluator
    }

    public func evaluate(
        _ evidence: ProximityReaderEvidence
    ) async throws -> ProximityReaderTrustDecision {
        try await evaluator.evaluate(evidence: evidence.toKMPEvidence()).toSwiftDecision()
    }
}

/// Swift-native access to shared direct complete-CRL verification.
///
/// The application supplies issuer lookup certificates, selects the checked path scope, and owns
/// transport/cache policy. Lookup certificates do not establish trust. Unsupported CRL forms and
/// unavailable status remain indeterminate; verified revocation prevents disclosure.
public final class ProximityCRLRevocationEvaluator: ProximityReaderRevocationEvaluator, @unchecked Sendable {
    fileprivate let evaluator: WalletCore.ProximityCrlRevocationEvaluator

    /// Creates an explicit CRL evaluator for a reader revocation policy.
    /// - Parameters:
    ///   - issuerCertificatesDER: Public issuer lookup certificates, up to ten certificates.
    ///   - scope: Whether to check only the reader or also its issuing authorities.
    ///   - fetcher: Application transport with explicit timeout, redirect and destination policy.
    /// - Throws: ``WalletError/invalidInput(_:)`` when issuer input is invalid or exceeds bounds.
    public init(
        issuerCertificatesDER: [Data],
        scope: ProximityCRLScope,
        fetcher: any ProximityCRLFetcher
    ) throws {
        guard (1...10).contains(issuerCertificatesDER.count),
              issuerCertificatesDER.allSatisfy({ !$0.isEmpty && $0.count <= 65_536 }) else {
            throw WalletError.invalidInput("CRL issuer certificates exceed the supported bounds.")
        }
        WalletCoreRuntime.initializeIfNeeded()
        let kmpScope: WalletCore.ProximityCrlScope
        switch scope {
        case .readerCertificate: kmpScope = .readerCertificate
        case .validatedPath: kmpScope = .validatedPath
        case .readerCertificateAndIssuingAuthorities: kmpScope = .readerCertificateAndIssuingAuthorities
        }
        do {
            evaluator = try WalletCore.ProximityCrlRevocationEvaluator(
                issuerCertificatesDerBase64Url: issuerCertificatesDER.map { $0.base64URLEncodedString() },
                scope: kmpScope,
                fetcher: KMPProximityCRLFetcherAdapter(fetcher)
            )
        } catch {
            throw WalletError.invalidInput("CRL issuer certificates are invalid or exceed the supported bounds.")
        }
    }

    /// Verifies the configured certificate scope using current complete CRLs.
    /// - Parameter evidence: Authenticated reader evidence for one request scope.
    /// - Returns: Good, revoked or indeterminate status, independently of certificate-path trust.
    public func evaluate(_ evidence: ProximityReaderEvidence) async throws -> ProximityCertificateRevocationResult {
        try Task.checkCancellation()
        let result: any WalletCore.ProximityCertificateRevocationResult
        do {
            result = try await evaluator.evaluate(evidence: evidence.toKMPEvidence())
        } catch {
            try Task.checkCancellation()
            throw WalletError.internalFailure("CRL evaluation could not complete.")
        }
        try Task.checkCancellation()
        switch onEnum(of: result) {
        case .good:
            return .good
        case let .revoked(value):
            return .revoked(reason: value.reason)
        case let .indeterminate(value):
            return .indeterminate(reason: value.reason)
        }
    }
}

private final class KMPProximityCRLFetcherAdapter: WalletCore.ProximityCrlFetcher, @unchecked Sendable {
    private let fetcher: any ProximityCRLFetcher

    init(_ fetcher: any ProximityCRLFetcher) {
        self.fetcher = fetcher
    }

    func __fetch(url: String, maximumBytes: Int32) async throws -> any WalletCore.ProximityCrlFetchResult {
        guard let destination = URL(string: url) else {
            return WalletCore.ProximityCrlFetchResultUnavailable.shared
        }
        switch try await fetcher.fetch(from: destination, maximumBytes: Int(maximumBytes)) {
        case let .available(data):
            guard !data.isEmpty, data.count <= Int(maximumBytes) else {
                return WalletCore.ProximityCrlFetchResultUnavailable.shared
            }
            return WalletCore.ProximityCrlFetchResultAvailable(crlDerBase64Url: data.base64URLEncodedString())
        case .unavailable:
            return WalletCore.ProximityCrlFetchResultUnavailable.shared
        }
    }
}

private final class KMPProximityReaderRevocationEvaluatorAdapter:
    WalletCore.ProximityReaderRevocationEvaluator,
    @unchecked Sendable {
    private let evaluator: any ProximityReaderRevocationEvaluator

    init(_ evaluator: any ProximityReaderRevocationEvaluator) {
        self.evaluator = evaluator
    }

    func __evaluate(
        evidence: WalletCore.ProximityReaderEvidence
    ) async throws -> any WalletCore.ProximityCertificateRevocationResult {
        switch try await evaluator.evaluate(evidence.toSwiftEvidence()).storage {
        case .good:
            return WalletCore.ProximityCertificateRevocationResultGood.shared
        case let .revoked(reason):
            return WalletCore.ProximityCertificateRevocationResultRevoked(reason: reason)
        case let .indeterminate(reason):
            return WalletCore.ProximityCertificateRevocationResultIndeterminate(reason: reason)
        }
    }
}

private final class KMPProximityRICALSignerRevocationEvaluatorAdapter:
    WalletCore.ProximityRicalSignerRevocationEvaluator,
    @unchecked Sendable {
    private let evaluator: any ProximityRICALSignerRevocationEvaluator

    init(_ evaluator: any ProximityRICALSignerRevocationEvaluator) {
        self.evaluator = evaluator
    }

    func __evaluate(
        evidence: WalletCore.ProximityRicalSignerEvidence
    ) async throws -> any WalletCore.ProximityCertificateRevocationResult {
        let result = try await evaluator.evaluate(
            ProximityRICALSignerEvidence(
                providerID: evidence.providerId,
                certificateChainDER: try evidence.certificateChainDerBase64Url.map {
                    try decodedBase64URL($0, context: "RICAL signer certificate evidence")
                }
            )
        )
        switch result.storage {
        case .good:
            return WalletCore.ProximityCertificateRevocationResultGood.shared
        case let .revoked(reason):
            return WalletCore.ProximityCertificateRevocationResultRevoked(reason: reason)
        case let .indeterminate(reason):
            return WalletCore.ProximityCertificateRevocationResultIndeterminate(reason: reason)
        }
    }
}

private final class KMPProximityRICALProviderAdapter:
    WalletCore.ProximityRicalProvider,
    @unchecked Sendable {
    private let provider: any ProximityRICALProvider

    init(_ provider: any ProximityRICALProvider) {
        self.provider = provider
    }

    func __current() async throws -> any WalletCore.ProximityRicalProviderResult {
        switch try await provider.current().storage {
        case let .available(signedRICAL):
            return WalletCore.ProximityRicalProviderResultAvailable(
                signedRicalBase64Url: signedRICAL.base64URLEncodedString()
            )
        case let .unavailable(reason):
            return WalletCore.ProximityRicalProviderResultUnavailable(reason: reason)
        case let .conflict(reason):
            return WalletCore.ProximityRicalProviderResultConflict(reason: reason)
        }
    }
}

private final class KMPProximityRICALConstraintEvaluatorAdapter:
    WalletCore.ProximityRicalConstraintEvaluator,
    @unchecked Sendable {
    private let evaluator: any ProximityRICALConstraintEvaluator

    init(_ evaluator: any ProximityRICALConstraintEvaluator) {
        self.evaluator = evaluator
    }

    func __accepts(
        constraints: [WalletCore.ProximityRicalTrustConstraint],
        reader: WalletCore.ProximityReaderEvidence
    ) async throws -> KotlinBoolean {
        let values = try constraints.map { constraint in
            ProximityRICALTrustConstraint(
                valuesCBOR: try constraint.valuesCborBase64Url.mapValues {
                    try decodedBase64URL($0, context: "RICAL trust constraint")
                }
            )
        }
        return KotlinBoolean(bool: try await evaluator.accepts(values, reader: reader.toSwiftEvidence()))
    }
}

private extension ProximityReaderTrustConfiguration {
    func toKMPConfiguration() -> WalletCore.ProximityReaderTrustConfiguration {
        WalletCore.ProximityReaderTrustConfiguration(
            trustAnchors: trustAnchors.map {
                WalletCore.ProximityReaderTrustAnchor(
                    certificateDerBase64Url: $0.certificateDER.base64URLEncodedString(),
                    displayName: $0.displayName
                )
            },
            ricalProviders: ricalProviders.map { configuration in
                WalletCore.ProximityRicalConfiguration(
                    providerId: configuration.providerID,
                    acceptedTypes: configuration.acceptedTypes,
                    providerTrustAnchors: configuration.providerTrustAnchors.map {
                        WalletCore.ProximityRicalProviderTrustAnchor(
                            certificateDerBase64Url: $0.certificateDER.base64URLEncodedString()
                        )
                    },
                    acceptedSignerCertificatePolicyOids: configuration.acceptedSignerCertificatePolicyOIDs,
                    signerRevocationPolicy: configuration.signerRevocationPolicy.toKMPPolicy(),
                    establishReaderTrust: configuration.establishReaderTrust,
                    provider: KMPProximityRICALProviderAdapter(configuration.provider),
                    constraintEvaluator: configuration.constraintEvaluator.map {
                        KMPProximityRICALConstraintEvaluatorAdapter($0)
                    }
                )
            },
            revocationPolicy: revocationPolicy.toKMPPolicy(),
            requiredIacaIssuerCertificateDerBase64Url: requiredIACAIssuerCertificateDER?.base64URLEncodedString()
        )
    }
}

private extension ProximityRICALSignerRevocationPolicy {
    func toKMPPolicy() -> any WalletCore.ProximityRicalSignerRevocationPolicy {
        switch self {
        case .notChecked:
            return WalletCore.ProximityRicalSignerRevocationPolicyNotChecked.shared
        case let .check(evaluator):
            return WalletCore.ProximityRicalSignerRevocationPolicyCheck(
                evaluator: KMPProximityRICALSignerRevocationEvaluatorAdapter(evaluator)
            )
        }
    }
}

private extension ProximityReaderRevocationPolicy {
    func toKMPPolicy() -> any WalletCore.ProximityReaderRevocationPolicy {
        switch self {
        case .notChecked:
            return WalletCore.ProximityReaderRevocationPolicyNotChecked.shared
        case let .check(evaluator):
            return WalletCore.ProximityReaderRevocationPolicyCheck(
                evaluator: (evaluator as? ProximityCRLRevocationEvaluator)?.evaluator
                    ?? KMPProximityReaderRevocationEvaluatorAdapter(evaluator)
            )
        }
    }
}

private extension ProximityReaderEvidence {
    func toKMPEvidence() -> WalletCore.ProximityReaderEvidence {
        WalletCore.ProximityReaderEvidence(
            scope: scope.toKMPScope(),
            authenticationIndex: Int32(authenticationIndex),
            certificateChainDerBase64Url: certificateChainDER.map { $0.base64URLEncodedString() }
        )
    }
}

private extension WalletCore.ProximityReaderEvidence {
    func toSwiftEvidence() throws -> ProximityReaderEvidence {
        ProximityReaderEvidence(
            scope: scope.toSwiftScope(),
            authenticationIndex: Int(authenticationIndex),
            certificateChainDER: try certificateChainDerBase64Url.map {
                try decodedBase64URL($0, context: "reader certificate evidence")
            }
        )
    }
}

private extension WalletCore.ProximityReaderTrustDecision {
    func toSwiftDecision() throws -> ProximityReaderTrustDecision {
        try ProximityReaderTrustDecision(
            state: state.toSwiftTrust(),
            certificatePath: certificatePath.toSwiftPath(),
            revocation: revocation.toSwiftRevocation(),
            rical: rical.toSwiftRICAL(),
            displayName: displayName,
            reason: reason
        )
    }
}

private final class KMPProximityReaderTrustEvaluatorAdapter:
    WalletCore.ProximityReaderTrustEvaluator,
    @unchecked Sendable {
    private let evaluator: any ProximityReaderTrustEvaluator

    init(evaluator: any ProximityReaderTrustEvaluator) {
        self.evaluator = evaluator
    }

    func __evaluate(
        evidence: WalletCore.ProximityReaderEvidence
    ) async throws -> WalletCore.ProximityReaderTrustDecision {
        let decision = try await evaluator.evaluate(evidence.toSwiftEvidence())
        return WalletCore.ProximityReaderTrustDecision(
            state: decision.state.toKMPState(),
            certificatePath: decision.certificatePath.toKMPState(),
            revocation: decision.revocation.toKMPState(),
            rical: decision.rical.toKMPState(),
            displayName: decision.displayName,
            reason: decision.reason
        )
    }
}

private final class KMPProximityCredentialStatusEvaluatorAdapter:
    WalletCore.ProximityCredentialStatusEvaluator,
    @unchecked Sendable {
    private let evaluator: any ProximityCredentialStatusEvaluator

    init(evaluator: any ProximityCredentialStatusEvaluator) {
        self.evaluator = evaluator
    }

    func __evaluate(
        credential: WalletCore.ProximityCredentialStatusInput
    ) async throws -> WalletCore.ProximityCredentialStatus {
        let status = try await evaluator.evaluate(
            ProximityCredentialStatusInput(
                credentialID: credential.credentialId,
                documentType: credential.docType,
                issuer: credential.issuer,
                validFrom: credential.validFrom.toDate(),
                validUntil: credential.validUntil.toDate()
            )
        )
        switch status {
        case .valid: return .valid
        case .revoked: return .revoked
        case .indeterminate: return .indeterminate
        }
    }
}

private final class KMPProximityApplicationProfileAdapter:
    WalletCore.ProximityApplicationProfile,
    @unchecked Sendable {
    private let profile: any ProximityApplicationProfile

    init(_ profile: any ProximityApplicationProfile) {
        self.profile = profile
    }

    var id: String { profile.id }

    func __evaluate(
        input: WalletCore.ProximityApplicationProfileInput
    ) async throws -> any WalletCore.ProximityApplicationProfileResult {
        guard let deviceRequest = Data(base64URLEncoded: input.deviceRequestBase64Url) else {
            throw WalletError.internalFailure("Wallet core returned an invalid application-profile request")
        }
        let result = try await profile.evaluate(
            ProximityApplicationProfileInput(
                deviceRequest: deviceRequest,
                credentials: swiftArray(input.credentials, of: WalletCore.ProximityApplicationCredential.self).map {
                    ProximityApplicationCredential(
                        credentialID: $0.credentialId,
                        documentType: $0.docType,
                        label: $0.label
                    )
                },
                requestedDocuments: swiftArray(
                    input.requestedDocuments,
                    of: WalletCore.ProximityApplicationDocumentRequest.self
                ).map { try $0.toSwiftRequest() },
                readerAuthentication: swiftArray(
                    input.readerAuthentication,
                    of: WalletCore.ProximityReaderAuthentication.self
                ).map { try $0.toSwiftAuthentication() }
            )
        )
        switch result {
        case .notRecognized:
            return WalletCore.ProximityApplicationProfileResultNotRecognized()
        case let .rejected(reason):
            return WalletCore.ProximityApplicationProfileResultRejected(reason: reason)
        case let .recognized(authorization):
            return WalletCore.ProximityApplicationProfileResultRecognized(
                authorization: WalletCore.ProximityApplicationAuthorization(
                    profileId: authorization.profileID,
                    displayTitle: authorization.displayTitle,
                    details: authorization.details.map {
                        WalletCore.ProximityApplicationAuthorizationDetail(
                            id: $0.id,
                            label: $0.label,
                            value: $0.value
                        )
                    },
                    compatibleCredentialIds: authorization.compatibleCredentialIDs,
                    deviceSignedElements: authorization.deviceSignedElements.map {
                        WalletCore.ProximityDeviceSignedElement(
                            credentialId: $0.credentialID,
                            namespace: $0.namespace,
                            elementIdentifier: $0.elementIdentifier,
                            valueCborBase64Url: $0.valueCBOR.base64URLEncodedString()
                        )
                    },
                    resultBindingDigestBase64Url: authorization.resultBindingDigest.base64URLEncodedString()
                )
            )
        }
    }
}

final class KMPProximityPresentationSessionBridge:
    ProximitySessionBridge,
    @unchecked Sendable {
    private let session: any WalletCore.ProximitySession
    private let nfcHost: IOSNfcHostPlatformAdapter

    init(session: any WalletCore.ProximitySession, nfcHost: IOSNfcHostPlatformAdapter) {
        self.session = session
        self.nfcHost = nfcHost
    }

    var connectedRoute: ProximityConnectedRoute? {
        guard let route = session.connectedRoute else { return nil }
        let engagement: ProximityEngagementMethod
        switch route.engagement {
        case .qr: engagement = .qr
        case .nfc: engagement = .nfc
        }
        let transport: ProximityTransport
        switch route.transport {
        case .bluetoothLowEnergy: transport = .bluetoothLowEnergy
        case .nfc: transport = .nfc
        case .wifiAware: transport = .wifiAware
        }
        return .init(engagement: engagement, transport: transport)
    }

    var sharingPlan: ProximitySharingPlan? { try? session.sharingPlan?.toSwiftSharingPlan() }

    var systemPresentationActive: Bool {
        guard let projected = try? session.state.value.toSwiftState(),
              projected.legalActions.contains(.cancel) else { return false }
        return nfcHost.isPresenting
    }

    func presentNfc() async {
        guard let projected = try? session.state.value.toSwiftState(),
              case .engagementReady(let engagements) = projected,
              engagements.contains(where: { if case .nfc = $0 { return true }; return false }) else { return }
        await nfcHost.present()
    }

    var states: AsyncStream<ProximityState> {
        AsyncStream { continuation in
            let task = Task { [session] in
                let flow = SkieSwiftFlow<any WalletCore.ProximityState>(
                    SkieKotlinFlow(session.state)
                )
                for await state in flow {
                    do {
                        continuation.yield(try state.toSwiftState())
                    } catch {
                        continuation.yield(
                            .failed(
                                ProximityError(
                                    category: .internalFailure,
                                    code: "invalid_sdk_state",
                                    message: "The wallet returned an invalid proximity session state",
                                    recovery: .none
                                )
                            )
                        )
                        break
                    }
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func dispatchStatusReviewed(_ action: ProximityAction, reviewedStatus: [String: String]) async throws -> ProximityActionResult {
        try await session.dispatchStatusReviewed(action: action.toKMPAction(), reviewedStatus: reviewedStatus).toSwiftResult()
    }

    func dispatch(
        _ action: ProximityAction
    ) async throws -> ProximityActionResult {
        try await session.dispatch(action: action.toKMPAction()).toSwiftResult()
    }

    func close() async {
        try? await session.close()
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceBatchSession {
    func toSwiftIssuanceSession() throws -> IssuanceSession {
        IssuanceSession(
            id: id,
            offer: try offer.toSwiftIssuanceOfferPreview(batchSize: batchSize?.intValue, displayMetadata: credentialDisplayMetadata)
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceOfferPreview {
    func toSwiftIssuanceOfferPreview(batchSize: Int?, displayMetadata: [String: String]) throws -> IssuanceOfferPreview {
        IssuanceOfferPreview(
            grant: grant == .authorizationCode ? .authorizationCode : .preAuthorizedCode,
            issuer: issuer.toSwiftIssuanceIssuerPreview(),
            credentials: swiftArray(credentials, of: Waltid_openid4vc_walletWalletIssuanceCredentialPreview.self)
                .map { $0.toSwiftIssuanceCredentialPreview(metadataJSON: displayMetadata[$0.configurationId]) },
            transactionCode: transactionCode?.toSwiftIssuanceTransactionCode(),
            batchSize: batchSize
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceIssuerPreview {
    func toSwiftIssuanceIssuerPreview() -> IssuanceIssuerPreview {
        IssuanceIssuerPreview(
            identifier: identifier,
            name: name,
            locale: locale,
            logoURI: logoUri.flatMap(URL.init(string:)),
            logoAltText: logoAltText,
            metadataProvenance: metadataProvenance.toSwiftMetadataProvenance()
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceMetadataProvenance {
    func toSwiftMetadataProvenance() -> MetadataProvenance {
        switch self {
        case is Waltid_openid4vc_walletWalletIssuanceMetadataProvenanceUnsigned:
            return .unsigned
        case let signed as Waltid_openid4vc_walletWalletIssuanceMetadataProvenanceSigned:
            return .signed(
                SignedMetadataProvenance(
                    compactJWT: signed.compactJwt,
                    algorithm: signed.algorithm,
                    keyID: signed.keyId,
                    trustType: signed.trustType == .trustedIssuer ? .trustedIssuer : .trustedDelegate
                )
            )
        default:
            preconditionFailure("Unsupported issuer metadata provenance: \(type(of: self))")
        }
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceCredentialPreview {
    func toSwiftIssuanceCredentialPreview(metadataJSON: String?) -> IssuanceCredentialPreview {
        IssuanceCredentialPreview(
            configurationID: configurationId,
            format: format,
            name: name,
            descriptionText: descriptionText,
            logoURI: logoUri.flatMap(URL.init(string:)),
            logoAltText: logoAltText,
            backgroundColor: backgroundColor,
            backgroundImageURI: backgroundImageUri.flatMap(URL.init(string:)),
            textColor: textColor,
            vct: vct,
            doctype: doctype,
            metadataJSON: metadataJSON
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceTransactionCode {
    func toSwiftIssuanceTransactionCode() -> IssuanceTransactionCode {
        IssuanceTransactionCode(
            inputMode: inputMode,
            length: length.map { Int($0.int32Value) },
            descriptionText: descriptionText
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceAuthorization {
    func toSwiftIssuanceAuthorization() throws -> IssuanceAuthorization {
        guard let authorizationURL = URL(string: url), let callbackURL = URL(string: redirectUri) else {
            throw WalletError.internalFailure("Wallet core returned an invalid issuance URL.")
        }
        return IssuanceAuthorization(
            url: authorizationURL,
            state: state,
            redirectURI: callbackURL,
            pkce: IssuancePKCEState(
                codeChallenge: pkce.codeChallenge,
                codeChallengeMethod: pkce.codeChallengeMethod
            ),
            pushedAuthorizationRequestUsed: pushedAuthorizationRequestUsed,
            requestURIExpiresAt: requestUriExpiresAtEpochMilliseconds.map {
                Date(timeIntervalSince1970: TimeInterval($0.int64Value) / 1000.0)
            }
        )
    }
}

extension Waltid_openid4vc_walletWalletIssuanceOutcome {
    func toSwiftIssuanceOutcome() throws -> IssuanceOutcome {
        switch onEnum(of: self) {
        case let .stored(value):
            return .stored(
                sessionID: value.sessionId,
                credentialIDs: swiftArray(value.credentialIds, of: String.self)
            )
        case let .deferred(value):
            return .deferred(
                sessionID: value.sessionId,
                storedCredentialIDs: swiftArray(value.storedCredentialIds, of: String.self),
                credentials: swiftArray(
                    value.credentials,
                    of: Waltid_openid4vc_walletWalletDeferredCredential.self
                ).map { $0.toSwiftDeferredCredential() }
            )
        case let .cancelled(value):
            return .cancelled(sessionID: value.sessionId)
        case let .failed(value):
            let code = value.error.code.toSwiftIssuanceErrorCode()
            let target = value.failure?.toSwiftTargetFailure()
            let error = value.signingApprovalRequired
                ? IssuanceFailure(code: code, message: value.error.message, targetFailure: target, signingApprovalRequired: true)
                : IssuanceFailure(code: code, message: value.error.message, targetFailure: target, canRetryOffer: value.error.canRetryOffer)
            return .failed(
                sessionID: value.sessionId,
                error: error,
                storedCredentialIDs: swiftArray(value.storedCredentialIds, of: String.self),
                deferredCredentials: swiftArray(value.deferredCredentials, of: Waltid_openid4vc_walletWalletIssuanceContinuation.self)
                    .map { $0.toSwiftDeferredCredential() }
            )
        }
    }
}

extension IssuanceCredentialSelection {
    func toKMPSelection() throws -> MobileWalletCredentialSelection {
        let selection: any MobileWalletCredentialHolders
        switch holders {
        case .existing(let bindings):
            selection = MobileWalletCredentialHoldersExisting(bindings: bindings.map { MobileWalletHolderBinding(keyId: $0.keyID, did: $0.did) })
        case .newKeys(let count):
            selection = MobileWalletCredentialHoldersNewKeys(count: Int32(count))
        }
        return MobileWalletCredentialSelection(credentialConfigurationId: configurationID,
            holders: selection, credentialIdentifier: credentialIdentifier)
    }
}

private extension Waltid_openid4vc_walletWalletDeferredCredential {
    func toSwiftDeferredCredential() -> DeferredCredential {
        DeferredCredential(id: id, credentialConfigurationID: credentialConfigurationId,
            intervalSeconds: intervalSeconds?.int64Value, credentialIdentifier: credentialIdentifier)
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceContinuation {
    func toSwiftDeferredCredential() -> DeferredCredential {
        DeferredCredential(id: id, credentialConfigurationID: credentialConfigurationId,
            intervalSeconds: intervalSeconds?.int64Value, credentialIdentifier: credentialIdentifier,
            status: status.toSwift(), displayMetadataJSON: displayMetadataJson)
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceContinuationStatus {
    func toSwift() -> IssuanceContinuationStatus {
        switch self {
        case .awaitingIssuer: return .awaitingIssuer
        case .awaitingLocalSave: return .awaitingLocalSave
        case .remoteOutcomeUncertain: return .remoteOutcomeUncertain
        case .storageOutcomeUncertain: return .storageOutcomeUncertain
        default: return .unresolved
        }
    }
}

private extension Waltid_openid4vc_walletCredentialIssuanceFailure {
    func toSwiftTargetFailure() -> IssuanceTargetFailure {
        let stage: IssuanceFailureStage
        switch self.stage {
        case .proof: stage = .proof
        case .request: stage = .request
        case .response: stage = .response
        case .storage: stage = .storage
        case .observer: stage = .observer
        }
        return IssuanceTargetFailure(
            target: IssuanceCredentialTarget(configurationID: target.credentialConfigurationId, credentialIdentifier: target.credentialIdentifier),
            stage: stage,
            notAttempted: swiftArray(notAttempted, of: Waltid_openid4vci_walletCredentialIssuanceTarget.self).map {
                IssuanceCredentialTarget(configurationID: $0.credentialConfigurationId, credentialIdentifier: $0.credentialIdentifier)
            })
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceErrorCode {
    func toSwiftIssuanceErrorCode() -> IssuanceErrorCode {
        switch self {
        case .invalidSession: return .invalidSession
        case .invalidCallback: return .invalidCallback
        case .invalidInput: return .invalidInput
        case .authorizationFailed: return .authorizationFailed
        case .issuerMetadata: return .issuerMetadata
        case .issuerResponse: return .issuerResponse
        case .network: return .network
        case .remoteOutcomeUncertain: return .remoteOutcomeUncertain
        case .storageOutcomeUncertain: return .storageOutcomeUncertain
        case .crypto: return .crypto
        case .storage: return .storage
        case .protocol: return .protocol
        case .issuerNotTrusted: return .issuerNotTrusted
        case .issuerTrustUnavailable: return .issuerTrustUnavailable
        }
    }
}

private extension WalletConfiguration {
    func toKMPConfiguration() -> WalletBridgeConfiguration {
        WalletBridgeConfiguration(
            walletId: walletID,
            persistence: persistence.toKMPPersistence(),
            databaseKeyProvider: persistence.toKMPDatabaseKeyProvider(),
            attestation: attestation?.toKMPAttestationConfiguration(),
            walletProvider: walletProvider?.toKMPWalletProvider(),
            issuerMetadataTrustResolver: issuerMetadataTrustResolver.map {
                KMPIssuerMetadataTrustResolverAdapter(resolver: $0)
            },
            preferredLocales: preferredLocales,
            transactionDataProfiles: transactionDataProfiles.map { $0.toKMPTransactionDataProfile() },
            paymentCredentialIssuers: paymentCredentialIssuers.map { WalletBridgePaymentCredentialIssuer(issuer: $0.issuer, publicJwkJson: $0.publicJWKJSON, algorithm: $0.algorithm) },
            clientIdTrustConfiguration: clientIDTrustConfiguration.toKMPClientIDTrustConfiguration(),
            appGroupIdentifier: crossProcessAccess?.appGroupIdentifier,
            keychainAccessGroup: crossProcessAccess?.keychainAccessGroup,
            defaultKeyUseAuthorizationPolicy: defaultKeyUseAuthorizationPolicy.toKMPAuthorizationPolicy(),
            keyUseAuthorizationPrompt: Waltid_openid4vc_wallet_persistence_mobileKeyUseAuthorizationPrompt(
                reason: keyUseAuthorizationPrompt.message,
                cancelText: keyUseAuthorizationPrompt.cancelText
            ),
            signingIdentity: signingIdentity.toKMPSigningIdentityConfiguration()
        )
    }
}

final class KMPKeyAttestationProviderResolverAdapter: WalletBridgeKeyAttestationProviderResolver, @unchecked Sendable {
    private let resolver: any KeyAttestationProviderResolver

    init(resolver: any KeyAttestationProviderResolver) { self.resolver = resolver }

    func __resolve(credentialIssuer: String) async throws -> (any WalletBridgeKeyAttestationProvider)? {
        guard let provider = try await resolver.resolve(credentialIssuer: credentialIssuer) else { return nil }
        try Task.checkCancellation()
        return KMPKeyAttestationProviderAdapter(provider: provider)
    }
}

final class KMPKeyAttestationProviderAdapter: WalletBridgeKeyAttestationProvider, @unchecked Sendable {
    private let provider: any KeyAttestationProvider

    init(provider: any KeyAttestationProvider) {
        self.provider = provider
    }

    var verificationPublicJwk: String { provider.verificationPublicJWK }

    func __attest(request: WalletBridgeKeyAttestationRequest) async throws -> String {
        try await provider.attest(KeyAttestationRequest(
            credentialIssuer: request.credentialIssuer,
            proofKeyJWK: request.proofKeyJwk,
            nonce: request.nonce,
            requiredKeyStorage: request.requiredKeyStorage,
            requiredUserAuthentication: request.requiredUserAuthentication
        ))
    }
}

private final class KMPIssuerMetadataTrustResolverAdapter: WalletBridgeIssuerMetadataTrustResolver, @unchecked Sendable {
    private let resolver: any IssuerMetadataTrustResolver

    init(resolver: any IssuerMetadataTrustResolver) {
        self.resolver = resolver
    }

    func __verify(compactJwt: String, expectedCredentialIssuer: String) async throws -> WalletBridgeIssuerMetadataSigner {
        let signer = try await resolver.verify(
            compactJWT: compactJwt,
            expectedCredentialIssuer: expectedCredentialIssuer
        )
        return WalletBridgeIssuerMetadataSigner(
            keyId: signer.keyID,
            algorithm: signer.algorithm,
            trustType: signer.trustType.toKMPTrustType()
        )
    }
}

private extension MetadataTrustType {
    func toKMPTrustType() -> WalletBridgeIssuerMetadataSignerTrustType {
        switch self {
        case .trustedIssuer:
            return .trustedIssuer
        case .trustedDelegate:
            return .trustedDelegate
        }
    }
}

private extension WalletClientIDTrustConfiguration {
    func toKMPClientIDTrustConfiguration() -> WalletBridgeClientIdTrustConfiguration {
        WalletBridgeClientIdTrustConfiguration(
            x509TrustAnchorsPem: x509TrustAnchorsPEM,
            preRegisteredClientMetadataJson: preRegisteredClientMetadataJSON,
            registrationTrustAnchorsPem: registrationTrustAnchorsPEM,
            registrationSubjects: registrationSubjects,
            registrationStatusSignerCertificates: registrationStatusSignerCertificates
        )
    }
}

private extension WalletTransactionDataProfile {
    func toKMPTransactionDataProfile() -> MobileWalletTransactionDataProfile {
        MobileWalletTransactionDataProfile(
            type: type,
            displayName: displayName,
            fields: fields
        )
    }
}

private extension WalletPersistence {
    func toKMPPersistence() -> WalletBridgePersistence {
        WalletBridgePersistence(
            databaseKey: databaseKey.toKMPDatabaseKeyConfiguration(),
            credentialStore: credentialStore.map { KMPWalletCredentialStoreAdapter(store: $0) },
            didStore: didStore.map { KMPWalletDidStoreAdapter(store: $0) }
        )
    }

    func toKMPDatabaseKeyProvider() -> WalletBridgeDatabaseEncryptionKeyProvider? {
        databaseKey.toKMPDatabaseKeyProvider()
    }
}

private extension WalletDatabaseKeyConfiguration {
    func toKMPDatabaseKeyConfiguration() -> WalletBridgeDatabaseKeyConfiguration {
        switch self {
        case .managed:
            return .managed
        case .provided:
            return .provided
        }
    }

    func toKMPDatabaseKeyProvider() -> WalletBridgeDatabaseEncryptionKeyProvider? {
        switch self {
        case .managed:
            return nil
        case let .provided(provider):
            return KMPWalletDatabaseKeyProviderAdapter(provider: provider)
        }
    }
}

private final class KMPWalletDatabaseKeyProviderAdapter: WalletBridgeDatabaseEncryptionKeyProvider, @unchecked Sendable {
    private let provider: any WalletDatabaseKeyProvider

    init(provider: any WalletDatabaseKeyProvider) {
        self.provider = provider
    }

    func __getOrCreateKey(walletId: String, databaseName: String) async throws -> WalletBridgeDatabaseEncryptionKey {
        let key = try await provider.databaseKey(walletID: walletId, databaseName: databaseName)
        return WalletBridgeDatabaseEncryptionKey(
            keyId: key.keyID,
            material: key.material.toKotlinByteArray()
        )
    }

    func __deleteKey(walletId: String, databaseName: String) async throws {
        try await provider.deleteDatabaseKey(walletID: walletId, databaseName: databaseName)
    }
}

private final class KMPWalletCredentialStoreAdapter: WalletBridgeCredentialStore, @unchecked Sendable {
    private let store: any WalletCredentialStore

    init(store: any WalletCredentialStore) {
        self.store = store
    }

    func __getCredential(id: String) async throws -> WalletBridgeStoredCredential? {
        try await store.credential(id: id)?.toKMPStoredCredential()
    }

    func __listCredentials() async throws -> [WalletBridgeStoredCredential] {
        try await store.credentials().map { $0.toKMPStoredCredential() }
    }

    func __addCredential(entry: WalletBridgeStoredCredential) async throws {
        try await store.addCredential(entry.toSwiftStoredCredential())
    }

    func __removeCredential(id: String) async throws -> KotlinBoolean {
        KotlinBoolean(bool: try await store.removeCredential(id: id))
    }
}

private final class KMPWalletDidStoreAdapter: WalletBridgeDidStore, @unchecked Sendable {
    private let store: any WalletDidStore

    init(store: any WalletDidStore) {
        self.store = store
    }

    func __getDid(did: String) async throws -> WalletBridgeStoredDid? {
        try await store.did(id: did)?.toKMPStoredDid()
    }

    func __listDids() async throws -> [WalletBridgeStoredDid] {
        try await store.dids().map { $0.toKMPStoredDid() }
    }

    func __addDid(entry: WalletBridgeStoredDid) async throws {
        try await store.addDid(entry.toSwiftStoredDid())
    }

    func __removeDid(did: String) async throws -> KotlinBoolean {
        KotlinBoolean(bool: try await store.removeDid(id: did))
    }
}

private extension StoredCredential {
    func toKMPStoredCredential() -> WalletBridgeStoredCredential {
        WalletBridgeStoredCredential(
            id: id,
            serializedCredential: serializedCredential,
            format: format,
            label: label,
            addedAt: addedAt.map { ISO8601DateFormatter().string(from: $0) },
            metadataJson: metadataJSON
        )
    }
}

private extension WalletBridgeStoredCredential {
    func toSwiftStoredCredential() -> StoredCredential {
        StoredCredential(
            id: id,
            serializedCredential: serializedCredential,
            format: format,
            label: label,
            addedAt: addedAt.flatMap(parseWalletISO8601Date),
            metadataJSON: metadataJson
        )
    }
}

private extension StoredDid {
    func toKMPStoredDid() -> WalletBridgeStoredDid {
        WalletBridgeStoredDid(
            did: did,
            documentJson: documentJSON
        )
    }
}

private extension WalletBridgeStoredDid {
    func toSwiftStoredDid() -> StoredDid {
        StoredDid(
            did: did,
            documentJSON: documentJson
        )
    }
}

extension Data {
    func toKotlinByteArray() -> KotlinByteArray {
        let bytes = [UInt8](self)
        let array = KotlinByteArray(size: Int32(bytes.count))

        for (index, byte) in bytes.enumerated() {
            array.set(index: Int32(index), value: Int8(bitPattern: byte))
        }

        return array
    }
}

private final class KMPProviderSource: WalletBridgeProviderSource {
    let source: @Sendable () throws -> WalletProviderConnection?

    init(_ source: @escaping @Sendable () throws -> WalletProviderConnection?) { self.source = source }

    func resolve() throws -> any WalletBridgeProvider {
        try Task.checkCancellation()
        return KMPProvider(try source())
    }
}

private final class KMPProvider: WalletBridgeProvider {
    let connection: WalletProviderConnection?

    init(_ connection: WalletProviderConnection?) { self.connection = connection }

    var configuration: WalletProviderConfig? { connection?.configuration.toKMPWalletProvider() }

    func bearerToken() throws -> String {
        try Task.checkCancellation()
        return try connection?.bearerToken() ?? ""
    }
}

private extension WalletProviderConfiguration {
    func toKMPWalletProvider() -> WalletProviderConfig {
        WalletProviderConfig(
            baseUrl: baseURL,
            servicePath: servicePath,
            bearerToken: bearerToken,
            hostHeader: hostHeader,
            composition: composition
        )
    }
}

private extension WalletAttestationConfiguration {
    func toKMPAttestationConfiguration() -> WalletAttestationConfig {
        WalletAttestationConfig(
            baseUrl: baseURL,
            attesterPath: attesterPath,
            bearerToken: bearerToken,
            hostHeader: hostHeader
        )
    }
}

private extension WalletKeyType {
    func toKMPKeyType() -> MobileWalletKeyType {
        switch self {
        case .ed25519:
            return .ed25519
        case .secp256k1:
            return .secp256k1
        case .secp256r1:
            return .secp256r1
        case .secp384r1:
            return .secp384r1
        case .secp521r1:
            return .secp521r1
        case .rsa:
            return .rsa
        case .rsa3072:
            return .rsa3072
        case .rsa4096:
            return .rsa4096
        }
    }
}

extension WalletKeyUseAuthorizationPolicy {
    func toKMPAuthorizationPolicy() -> WalletBridgeKeyUseAuthorizationPolicy {
        switch self {
        case .none:
            return WalletBridgeKeyUseAuthorizationPolicy(
                type: .none,
                timeoutSeconds: nil
            )
        case .biometricCurrentSet:
            return WalletBridgeKeyUseAuthorizationPolicy(
                type: .biometricCurrentSet,
                timeoutSeconds: nil
            )
        case .biometricAny:
            return WalletBridgeKeyUseAuthorizationPolicy(type: .biometricAny, timeoutSeconds: nil)
        case .deviceCredential(let timeoutSeconds):
            precondition((0...30).contains(timeoutSeconds))
            return WalletBridgeKeyUseAuthorizationPolicy(type: .deviceCredential, timeoutSeconds: KotlinInt(int: Int32(timeoutSeconds)))
        case .biometricOrDeviceCredential(let timeoutSeconds):
            precondition((0...30).contains(timeoutSeconds))
            return WalletBridgeKeyUseAuthorizationPolicy(type: .biometricOrDeviceCredential, timeoutSeconds: KotlinInt(int: Int32(timeoutSeconds)))
        case .biometricTimedReuse(let timeoutSeconds):
            precondition((1...30).contains(timeoutSeconds), "Timed biometric reuse timeout must be between 1 and 30 seconds")
            return WalletBridgeKeyUseAuthorizationPolicy(
                type: .biometricTimedReuse,
                timeoutSeconds: KotlinInt(int: Int32(timeoutSeconds))
            )
        }
    }
}

private extension WalletBridgeKeyUseAuthorizationPolicy {
    func toSwiftAuthorizationPolicy() -> WalletKeyUseAuthorizationPolicy {
        switch type {
        case .none: return .none
        case .biometricCurrentSet: return .biometricCurrentSet
        case .biometricAny: return .biometricAny
        case .deviceCredential: return .deviceCredential(timeoutSeconds: Int(timeoutSeconds?.intValue ?? 0))
        case .biometricOrDeviceCredential: return .biometricOrDeviceCredential(timeoutSeconds: Int(timeoutSeconds?.intValue ?? 0))
        case .biometricTimedReuse:
            guard let timeoutSeconds else {
                preconditionFailure("Timed biometric reuse preflight omitted its timeout")
            }
            return .biometricTimedReuse(timeoutSeconds: Int(timeoutSeconds.intValue))
        }
    }
}

func toSwiftAuthorizationPolicy(
    _ policy: any Waltid_crypto2KeyUseAuthorizationPolicy
) -> WalletKeyUseAuthorizationPolicy {
    switch onEnum(of: policy) {
    case .none:
        return .none
    case .biometricCurrentSet:
        return .biometricCurrentSet
    case .biometricAny: return .biometricAny
    case .deviceCredential(let credential): return .deviceCredential(timeoutSeconds: Int(credential.timeoutSeconds))
    case .biometricOrDeviceCredential(let credential): return .biometricOrDeviceCredential(timeoutSeconds: Int(credential.timeoutSeconds))
    case .biometricTimedReuse(let timedReuse):
        return .biometricTimedReuse(timeoutSeconds: Int(timedReuse.timeoutSeconds))
    }
}

private extension WalletBridgeKeyUseAuthorizationReuseEnforcement {
    func toSwiftAuthorizationReuseEnforcement() -> WalletKeyUseAuthorizationReuseEnforcement {
        switch self {
        case .platformKeyStore: return .platformKeyStore
        case .providerProcess: return .providerProcess
        }
    }
}

private extension WalletBridgeKeyUseAuthorizationReuseTimeoutValidation {
    func toSwiftAuthorizationTimeoutValidation() -> WalletKeyUseAuthorizationReuseTimeoutValidation {
        switch self {
        case .independentReadback: return .independentReadback
        case .providerConfigurationOnly: return .providerConfigurationOnly
        }
    }
}

private extension Waltid_crypto2KeyUseAuthorizationUnsupportedReason {
    func toSwiftAuthorizationUnsupportedReason() -> WalletKeyUseAuthorizationUnsupportedReason {
        switch self {
        case .unsupportedCombination: return .unsupportedCombination
        case .biometricUnavailable: return .biometricUnavailable
        case .biometricNotEnrolled: return .biometricNotEnrolled
        case .deviceCredentialNotSet: return .deviceCredentialNotSet
        }
    }
}

private extension Waltid_crypto2KeyUseAuthorizationFailure {
    func toSwiftAuthorizationFailure() -> WalletKeyUseAuthorizationFailure {
        switch self {
        case .unsupportedCombination: return .unsupportedCombination
        case .biometricUnavailable: return .biometricUnavailable
        case .biometricNotEnrolled: return .biometricNotEnrolled
        case .deviceCredentialNotSet: return .deviceCredentialNotSet
        case .interactionContextUnavailable: return .interactionContextUnavailable
        case .authorizationNotCompleted: return .authorizationNotCompleted
        case .protectedKeyUnavailable: return .protectedKeyUnavailable
        case .invalidStoredKeyMetadata: return .invalidStoredKeyMetadata
        }
    }
}

extension WalletBridgeCredentialRead {
    func toSwiftCredential() -> Credential {
        // Advisory decoding cannot remove an otherwise readable credential. The status snapshot /
        // stream still reports invalid status data explicitly; nil is never a clear assessment.
        credential.toSwiftCredential(status: try? decodeCredentialStatus(CredentialStatus.self, json: statusJson))
    }
}

private extension MobileWalletCredential {
    func toSwiftCredential(status: CredentialStatus? = nil) -> Credential {
        Credential(
            id: id,
            format: format,
            issuer: issuer,
            subject: subject,
            label: label,
            addedAt: addedAt.flatMap(parseWalletISO8601Date),
            credentialDataJSON: requiredCredentialDataJSON(credentialDataJson),
            metadataJSON: metadataJson,
            status: status
        )
    }
}

private extension MobileWalletPresentationPreviewResult {
    func toSwiftPreviewResult() throws -> PresentationPreviewResult {
        switch self {
        case let result as MobileWalletPresentationPreviewResultReady:
            return .ready(result.preview.toSwiftPreview())
        case let result as MobileWalletPresentationPreviewResultInvalid:
            return .invalid(
                PresentationPreviewError(
                    previewHandle: PresentationPreviewHandle(value: result.previewHandle.value),
                    request: result.request.toSwiftRequestContext(),
                    code: result.errorCode.toSwiftErrorCode(),
                    message: result.message
                )
            )
        default:
            throw WalletError.internalFailure("Unsupported presentation preview result: \(type(of: self))")
        }
    }
}

private extension AnnexCParsedRequest {
    func toKMPParsedRequest() -> MobileWalletAnnexCParsedRequest {
        MobileWalletAnnexCParsedRequest(
            documents: documents.map {
                MobileWalletAnnexCDocumentRequest(
                    docType: $0.documentType,
                    namespaces: $0.namespaces
                )
            }
        )
    }
}

private extension MobileWalletDigitalCredentialCapabilities {
    func toSwiftCapabilities() -> DigitalCredentialCapabilities {
        DigitalCredentialCapabilities(
            platform: platform,
            platformAvailable: platformAvailable,
            minimumOSVersion: minimumOsVersion,
            registrationAvailable: registrationAvailable,
            capabilities: swiftArray(capabilities, of: MobileWalletDigitalCredentialCapability.self).map {
                DigitalCredentialCapability(
                    protocolIdentifier: $0.protocol,
                    // `identifier`, not String(describing:): SKIE renders these as Swift enums, so
                    // describing them would publish compiler-derived case names as API.
                    credentialFormats: swiftArray($0.credentialFormats, of: MobileWalletDigitalCredentialFormat.self).map(\.identifier),
                    requestProtection: swiftArray($0.requestProtection, of: MobileWalletDigitalCredentialRequestProtection.self).map(\.identifier),
                    responseProtection: swiftArray($0.responseProtection, of: MobileWalletDigitalCredentialResponseProtection.self).map(\.identifier),
                    supported: $0.supported,
                    unsupportedReason: $0.unsupportedReason
                )
            }
        )
    }
}

private extension MobileWalletAnnexCPreview {
    func toSwiftPreview() -> AnnexCPresentationPreview {
        AnnexCPresentationPreview(
            requestID: requestId,
            verifiedOrigin: verifiedOrigin,
            parsedRequest: AnnexCParsedRequest(
                documents: swiftArray(parsedRequest.documents, of: MobileWalletAnnexCDocumentRequest.self).map {
                    AnnexCDocumentRequest(documentType: $0.docType, namespaces: $0.namespaces)
                }
            ),
            credentialOptions: swiftArray(credentialOptions, of: MobileWalletPresentationCredentialOption.self).map { $0.toSwiftCredentialOption() },
            readerTrust: readerAuthentication.toSwiftReaderTrust(decision: readerTrust)
        )
    }
}

private extension MobileWalletReaderAuthentication {
    func toSwiftReaderTrust(decision: Waltid_mdoc_reader_trustReaderTrustDecision?) -> ReaderTrust {
        switch self {
        case .notApplicable: return .notApplicable
        case .notAuthenticated: return .notAuthenticated
        case .pendingRawRequest: return .pendingRawRequest
        case .verified:
            guard let decision else { return .untrusted(reason: "No reader trust decision was made") }
            if decision.state == .trusted, let displayName = decision.displayName {
                return .trusted(certificateSubject: displayName)
            }
            return .untrusted(reason: decision.reason ?? "The reader is not trusted")
        }
    }
}

private extension MobileWalletPresentationPreview {
    func toSwiftPreview() -> PresentationPreview {
        PresentationPreview(
            previewHandle: PresentationPreviewHandle(value: previewHandle.value),
            request: request.toSwiftRequestInfo(),
            credentialOptions: swiftArray(credentialOptions, of: MobileWalletPresentationCredentialOption.self)
                .map { $0.toSwiftCredentialOption() },
            credentialRequirements: swiftArray(credentialRequirements, of: MobileWalletPresentationCredentialRequirement.self)
                .map { $0.toSwiftCredentialRequirement() }
        )
    }
}

private extension MobileWalletPresentationRequestContext {
    func toSwiftRequestContext() -> PresentationRequestContext {
        PresentationRequestContext(
            clientID: clientId,
            verifierMetadata: verifierMetadata?.toSwiftVerifierMetadata(),
            requestAuthentication: requestAuthentication.toSwiftRequestAuthentication(),
            responseURI: responseUri.flatMap(URL.init(string:)),
            state: state,
            nonce: nonce,
            responseEncryption: responseEncryption.toSwiftResponseEncryption()
        )
    }
}

private extension MobileWalletPresentationRequestInfo {
    func toSwiftRequestInfo() -> PresentationRequestInfo {
        PresentationRequestInfo(
            clientID: clientId,
            verifierMetadata: verifierMetadata?.toSwiftVerifierMetadata(),
            requestAuthentication: requestAuthentication.toSwiftRequestAuthentication(),
            responseURI: responseUri.flatMap(URL.init(string:)),
            state: state,
            nonce: nonce,
            responseEncryption: responseEncryption.toSwiftResponseEncryption(),
            responseMode: responseMode,
            transactionData: swiftArray(transactionData, of: MobileWalletTransactionDataItem.self)
                .map { $0.toSwiftTransactionData() }
        )
    }
}

private extension MobileWalletRequestAuthentication {
    func toSwiftRequestAuthentication() -> PresentationRequestAuthentication {
        switch self {
        case is MobileWalletRequestAuthenticationUnauthenticated:
            return .unauthenticated
        case let authenticated as MobileWalletRequestAuthenticationAuthenticated:
            return .authenticated(
                compactRequestObject: authenticated.compactRequestObject,
                algorithm: authenticated.algorithm,
                keyID: authenticated.keyId,
                clientIDScheme: authenticated.clientIdScheme.toSwiftClientIDScheme()
            )
        default:
            preconditionFailure("Unsupported request authentication: \(type(of: self))")
        }
    }
}

private extension MobileWalletClientIdScheme {
    func toSwiftClientIDScheme() -> PresentationClientIDScheme {
        switch self {
        case .preRegistered:
            return .preRegistered
        case .redirectUri:
            return .redirectURI
        case .x509SanDns:
            return .x509SanDNS
        case .x509Hash:
            return .x509Hash
        case .decentralizedIdentifier:
            return .decentralizedIdentifier
        case .verifierAttestation:
            return .verifierAttestation
        case .openidFederation:
            return .openIDFederation
        }
    }
}

private extension MobileWalletResponseEncryption {
    func toSwiftResponseEncryption() -> PresentationResponseEncryption {
        guard isRequired else { return .notRequired }
        guard let keyManagementAlgorithm,
              let contentEncryptionAlgorithm,
              let verifierKeyThumbprint else {
            preconditionFailure("Required response encryption is missing selected metadata")
        }
        return .required(
            ResponseEncryptionDetails(
                keyManagementAlgorithm: keyManagementAlgorithm,
                contentEncryptionAlgorithm: contentEncryptionAlgorithm,
                verifierKeyID: verifierKeyId,
                verifierKeyThumbprint: verifierKeyThumbprint
            )
        )
    }
}

private extension MobileWalletMetadataDisplay {
    func toSwiftMetadataDisplay() -> MetadataDisplay {
        MetadataDisplay(
            name: name,
            locale: locale,
            logoURI: logoUri,
            logoAltText: logoAltText,
            description: descriptionText,
            backgroundColor: backgroundColor,
            backgroundImageURI: backgroundImageUri,
            textColor: textColor
        )
    }
}

private extension MobileWalletVerifierMetadata {
    func toSwiftVerifierMetadata() -> VerifierMetadata {
        VerifierMetadata(
            display: display?.toSwiftMetadataDisplay(),
            clientURI: clientUri,
            policyURI: policyUri,
            termsOfServiceURI: termsOfServiceUri
        )
    }
}

private extension MobileWalletPresentationCredentialOption {
    func toSwiftCredentialOption() -> PresentationCredentialOption {
        PresentationCredentialOption(
            queryID: queryId,
            credentialID: credentialId,
            multiple: multiple,
            format: format,
            issuer: issuer,
            subject: subject,
            label: label,
            credentialDataJSON: requiredCredentialDataJSON(credentialDataJson),
            disclosures: swiftArray(disclosures, of: MobileWalletPresentationDisclosure.self)
                .map { $0.toSwiftDisclosure() },
            metadataJSON: metadataJson
        )
    }
}

private extension MobileWalletPresentationCredentialRequirement {
    func toSwiftCredentialRequirement() -> PresentationCredentialRequirement {
        PresentationCredentialRequirement(options: swiftStringMatrix(options))
    }
}

private func requiredCredentialDataJSON(_ value: String?) -> String {
    guard let value else {
        assertionFailure("KMP wallet returned nil credential data JSON for a non-null SDK field")
        return "{}"
    }
    return value
}

private func swiftStringMatrix(_ value: Any) -> [[String]] {
    swiftArray(value, of: Any.self).map { option in
        swiftArray(option, of: String.self)
    }
}

private extension MobileWalletPresentationDisclosure {
    func toSwiftDisclosure() -> PresentationDisclosure {
        PresentationDisclosure(
            path: path,
            name: name,
            valueJSON: valueJson,
            displayValue: displayValue,
            selectivelyDisclosable: selectivelyDisclosable,
            required: required,
            selectable: selectable,
            requested: requested
        )
    }
}

private extension MobileWalletTransactionDataItem {
    func toSwiftTransactionData() -> PresentationTransactionData {
        PresentationTransactionData(
            type: type,
            displayName: displayName,
            credentialQueryIDs: swiftArray(credentialQueryIds, of: String.self),
            supportedFields: swiftArray(supportedFields, of: String.self),
            rawJSON: rawJson,
            detailsJSON: detailsJson
        )
    }
}

private extension PresentationErrorCode {
    func toKMPErrorCode() -> MobileWalletPresentationErrorCode {
        switch self {
        case .accessDenied:
            return .accessDenied
        case .invalidRequest:
            return .invalidRequest
        case .invalidClient:
            return .invalidClient
        case .invalidScope:
            return .invalidScope
        case .unauthorizedClient:
            return .unauthorizedClient
        case .unsupportedResponseType:
            return .unsupportedResponseType
        case .serverError:
            return .serverError
        case .temporarilyUnavailable:
            return .temporarilyUnavailable
        case .vpFormatsNotSupported:
            return .vpFormatsNotSupported
        case .invalidRequestURIMethod:
            return .invalidRequestUriMethod
        case .invalidTransactionData:
            return .invalidTransactionData
        case .walletUnavailable:
            return .walletUnavailable
        }
    }
}

private extension MobileWalletPresentationErrorCode {
    func toSwiftErrorCode() -> PresentationErrorCode {
        switch self {
        case .accessDenied:
            return .accessDenied
        case .invalidRequest:
            return .invalidRequest
        case .invalidClient:
            return .invalidClient
        case .invalidScope:
            return .invalidScope
        case .unauthorizedClient:
            return .unauthorizedClient
        case .unsupportedResponseType:
            return .unsupportedResponseType
        case .serverError:
            return .serverError
        case .temporarilyUnavailable:
            return .temporarilyUnavailable
        case .vpFormatsNotSupported:
            return .vpFormatsNotSupported
        case .invalidRequestUriMethod:
            return .invalidRequestURIMethod
        case .invalidTransactionData:
            return .invalidTransactionData
        case .walletUnavailable:
            return .walletUnavailable
        }
    }
}

private extension MobileWalletPresentationResult {
    func toSwiftPresentationResult() throws -> PresentationResult {
        switch self {
        case let result as MobileWalletPresentationResultTransmittedSucceeded:
            let redirectURL: URL?
            if let value = result.redirectUrl {
                guard let url = URL(string: value) else {
                    throw WalletError.invalidInput("Invalid presentation redirect URL: \(value)")
                }
                redirectURL = url
            } else {
                redirectURL = nil
            }
            return .transmitted(
                .succeeded(
                    verifierResponseJSON: result.verifierResponseJson,
                    redirectURL: redirectURL
                )
            )
        case let result as MobileWalletPresentationResultPreparedOpenUrl:
            guard let url = URL(string: result.url) else {
                throw WalletError.invalidInput("Invalid presentation continuation URL: \(result.url)")
            }
            return .prepared(.openURL(url))
        case let result as MobileWalletPresentationResultPreparedSubmitForm:
            return .prepared(.submitForm(html: result.html))
        case let result as MobileWalletPresentationResultTransmittedFailed:
            return .transmitted(.failed(verifierResponseJSON: result.verifierResponseJson))
        default:
            throw WalletError.internalFailure("Unknown presentation result type: \(type(of: self))")
        }
    }
}

private func swiftArray<T>(_ value: Any, of type: T.Type) -> [T] {
    if let values = value as? [T] {
        return values
    }
    if let values = value as? NSArray {
        return values.compactMap { $0 as? T }
    }
    return []
}

private extension MobileWalletEvent {
    func toSwiftEvent() -> WalletEvent {
        switch self {
        case .issuanceOfferResolved: return .issuanceOfferResolved
        case .issuanceAttestationObtained: return .issuanceAttestationObtained
        case .issuanceTokenObtained: return .issuanceTokenObtained
        case .issuanceProofSigned: return .issuanceProofSigned
        case .issuanceCredentialReceived: return .issuanceCredentialReceived
        case .issuanceDeferred: return .issuanceDeferred
        case .issuanceCredentialStored: return .issuanceCredentialStored
        case .issuanceCompleted: return .issuanceCompleted
        case .issuanceFailed: return .issuanceFailed
        case .presentationRequestParsed: return .presentationRequestParsed
        case .presentationCredentialsSelected: return .presentationCredentialsSelected
        case .presentationSigned: return .presentationSigned
        case .presentationResponsePrepared: return .presentationResponsePrepared
        case .presentationSubmitted: return .presentationSubmitted
        case .presentationCompleted: return .presentationCompleted
        case .presentationFailed: return .presentationFailed
        }
    }
}

private extension WalletBridgeError {
    func toSwiftWalletError() -> WalletError {
        switch category {
        case .credentialStatusReviewChanged:
            return .credentialStatusReviewChanged
        case .presentationValidation:
            guard let presentationValidationFailure else {
                return .internalFailure("Presentation validation error did not include a failure reason")
            }
            return .presentationValidation(
                code: presentationValidationFailure.errorCode.toSwiftErrorCode(),
                message: presentationValidationFailure.message,
                responseSafetyFailure: presentationValidationFailure.responseSafetyFailure
            )
        case .invalidInput:
            return .invalidInput(message)
        case .network:
            return .network(message)
        case .issuer:
            return .issuer(message)
        case .verifier:
            return .verifier(message)
        case .storage:
            return .storage(message)
        case .crypto:
            return .crypto(message)
        case .credentialNotFound:
            return .credentialNotFound(message)
        case .paymentConsent:
            guard let paymentConsentFailure else {
                return .internalFailure("Payment consent error did not include a failure reason")
            }
            return .paymentConsent(paymentConsentFailure.toSwiftPaymentFailure(), message: message)
        case .authorization:
            guard let authorizationFailure else {
                return .internalFailure("Authorization error did not include a failure reason")
            }
            return .keyUseAuthorization(authorizationFailure.toSwiftAuthorizationFailure())
        case .cancelled:
            return .cancelled
        case .internalFailure:
            return .internalFailure(message)
        }
    }
}

private extension ProximityProfile {
    func toKMPProfile() -> WalletCore.ProximityProfile {
        switch self {
        case .iso1801352021: return .iso1801352021
        case .iso180135Edition2DIS2026: return .iso180135Edition2Dis2026
        case .eudiARF3FCAF202608: return .eudiArf3Fcaf202608
        }
    }
}

private extension WalletCore.ProximityProfile {
    func toSwiftProfile() -> ProximityProfile {
        switch self {
        case .iso1801352021: return .iso1801352021
        case .iso180135Edition2Dis2026: return .iso180135Edition2DIS2026
        case .eudiArf3Fcaf202608: return .eudiARF3FCAF202608
        }
    }
}

private extension ProximityBLERoles {
    func toKMPRoles() -> WalletCore.ProximityBleRoles {
        switch self {
        case .centralClient: return .centralClient
        case .peripheralServer: return .peripheralServer
        case .dual: return .dual
        }
    }
}

private extension ProximityBLEBearerPolicy {
    func toKMPPolicy() -> WalletCore.ProximityBleBearerPolicy {
        switch self {
        case .gattOnly: return .gattOnly
        case .preferL2CAP: return .preferL2cap
        }
    }
}

private extension ProximityBLEConfiguration {
    func toKMPConfiguration() -> WalletCore.ProximityBleConfiguration {
        WalletCore.ProximityBleConfiguration(
            roles: roles.toKMPRoles(),
            bearerPolicy: bearerPolicy.toKMPPolicy()
        )
    }
}

private extension ProximityNFCRetrievalConfiguration {
    func toKMPConfiguration() -> WalletCore.ProximityNfcRetrievalConfiguration {
        WalletCore.ProximityNfcRetrievalConfiguration(
            maximumCommandDataLength: Int32(maximumCommandDataLength),
            maximumResponseDataLength: Int32(maximumResponseDataLength)
        )
    }
}

private extension ProximityRetrievalOptions {
    func toKMPConfiguration() -> WalletCore.ProximityRetrievalOptions {
        WalletCore.ProximityRetrievalOptions(
            bluetoothLowEnergy: bluetoothLowEnergy?.toKMPConfiguration(),
            nfc: nfc?.toKMPConfiguration(),
            wifiAware: wifiAware
        )
    }
}

private extension ProximitySessionConfiguration {
    func toKMPConfiguration() -> any WalletCore.ProximitySessionConfiguration {
        switch self {
        case let .qr(retrieval):
            return WalletCore.ProximitySessionConfigurationQr(retrieval: retrieval.toKMPConfiguration())
        case let .nfc(configuration):
            return WalletCore.ProximitySessionConfigurationConventionalNfc(
                handover: configuration.handover == .staticHandover ? .static : .negotiated,
                retrieval: configuration.retrieval.toKMPConfiguration(),
                qrFallback: configuration.qrFallback?.toKMPConfiguration()
            )
        case let .provisionalNFCV2(configuration):
            return WalletCore.ProximitySessionConfigurationProvisionalNfcV2(
                maximumCommandDataLength: Int32(configuration.maximumCommandDataLength),
                bluetoothLowEnergy: configuration.bluetoothLowEnergy?.toKMPConfiguration(),
                qrFallback: configuration.qrFallback?.toKMPConfiguration(),
                wifiAware: configuration.wifiAware
            )
        }
    }
}

private extension WalletCore.ProximityBleConfiguration {
    func toSwiftConfiguration() -> ProximityBLEConfiguration {
        ProximityBLEConfiguration(
            roles: roles == .centralClient ? .centralClient : roles == .peripheralServer ? .peripheralServer : .dual,
            bearerPolicy: bearerPolicy == .gattOnly ? .gattOnly : .preferL2CAP
        )
    }
}

private extension WalletCore.ProximityRetrievalOptions {
    func toSwiftConfiguration() -> ProximityRetrievalOptions {
        ProximityRetrievalOptions(
            bluetoothLowEnergy: bluetoothLowEnergy?.toSwiftConfiguration(),
            nfc: nfc.map { ProximityNFCRetrievalConfiguration(
                maximumCommandDataLength: Int($0.maximumCommandDataLength),
                maximumResponseDataLength: Int($0.maximumResponseDataLength)
            ) },
            wifiAware: wifiAware
        )
    }
}

func swiftSession(_ session: any WalletCore.ProximitySessionConfiguration) -> ProximitySessionConfiguration {
    switch onEnum(of: session) {
    case let .qr(value): return .qr(value.retrieval.toSwiftConfiguration())
    case let .conventionalNfc(value):
        return .nfc(.init(
            handover: value.handover == .static ? .staticHandover : .negotiatedHandover,
            retrieval: value.retrieval.toSwiftConfiguration(),
            qrFallback: value.qrFallback?.toSwiftConfiguration()
        ))
    case let .provisionalNfcV2(value):
        return .provisionalNFCV2(.init(
            maximumCommandDataLength: Int(value.maximumCommandDataLength),
            bluetoothLowEnergy: value.bluetoothLowEnergy?.toSwiftConfiguration(),
            qrFallback: value.qrFallback?.toSwiftConfiguration(),
            wifiAware: value.wifiAware
        ))
    }
}

private extension ProximityReaderPolicy {
    func toKMPPolicy() -> WalletCore.ProximityReaderPolicy {
        switch self {
        case .allowAnonymousOrUntrusted: return .allowAnonymousOrUntrusted
        case .requireTrusted: return .requireTrusted
        }
    }
}

private extension ProximityDeviceAuthenticationPolicy {
    func toKMPPolicy() -> WalletCore.ProximityDeviceAuthenticationPolicy {
        switch self {
        case .signatureOnly: return .signatureOnly
        case .macOnly: return .macOnly
        case .preferSignature: return .preferSignature
        case .preferMAC: return .preferMac
        }
    }
}

private extension WalletCore.ProximityReaderAuthenticationScope {
    func toSwiftScope() -> ProximityReaderAuthenticationScope {
        switch onEnum(of: self) {
        case let .document(value): return .document(index: Int(value.index))
        case .wholeRequest: return .wholeRequest
        }
    }
}

private extension ProximityReaderAuthenticationScope {
    func toKMPScope() -> WalletCore.ProximityReaderAuthenticationScope {
        switch self {
        case .document(let index): return WalletCore.ProximityReaderAuthenticationScopeDocument(index: Int32(index.value))
        case .wholeRequest: return WalletCore.ProximityReaderAuthenticationScopeWholeRequest.shared
        }
    }
}

private extension ProximityReaderTrustState {
    func toKMPState() -> WalletCore.ProximityReaderTrustState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .validButUntrusted: return .validButUntrusted
        case .revoked: return .revoked
        case .trusted: return .trusted
        }
    }
}

private extension ProximityReaderCertificatePathState {
    func toKMPState() -> WalletCore.ProximityReaderCertificatePathState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .unknownAuthority: return .unknownAuthority
        case .invalid: return .invalid
        case .valid: return .valid
        }
    }
}

private extension ProximityReaderRevocationState {
    func toKMPState() -> WalletCore.ProximityReaderRevocationState {
        switch self {
        case .notChecked: return .notChecked
        case .good: return .good
        case .revoked: return .revoked
        case .indeterminate: return .indeterminate
        }
    }
}

private extension ProximityRICALState {
    func toKMPState() -> WalletCore.ProximityRicalState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .unavailable: return .unavailable
        case .invalid: return .invalid
        case .noMatchingAuthority: return .noMatchingAuthority
        case .matched: return .matched
        }
    }
}

extension WalletCore.ProximityCapabilities {
    func toSwiftCapabilities() -> ProximityCapabilities {
        ProximityCapabilities(
            profile: profile.toSwiftProfile(),
            session: swiftSession(session),
            qrEngagement: qrEngagement.toSwiftCapability(),
            nfcEngagement: nfcEngagement.toSwiftCapability(),
            bluetoothLowEnergy: bluetoothLowEnergy.toSwiftCapability(),
            nfcRetrieval: nfcRetrieval.toSwiftCapability(),
            nfcV2Retrieval: nfcV2Retrieval.toSwiftCapability(),
            wifiAwareRetrieval: wifiAwareRetrieval.toSwiftCapability()
        )
    }
}

extension WalletCore.ProximityTransportCapability {
    func toSwiftCapability() -> ProximityTransportCapability {
        let observation: ProximityRuntimeObservation
        switch onEnum(of: runtime) {
        case .notChecked: observation = .notChecked
        case .available: observation = .available
        case let .unavailable(value):
            observation = .unavailable(
                value.error.toSwiftError(),
                remediationActions: swiftArray(value.remediationActions, of: WalletCore.ProximityRemediationAction.self)
                    .map { $0.toSwiftAction() }
            )
        }
        return ProximityTransportCapability(
            implemented: implemented,
            profilePermitted: profilePermitted,
            runtime: observation,
            selected: selected
        )
    }
}

private extension WalletCore.ProximityRecovery {
    func toSwiftRecovery() -> ProximityRecovery {
        switch self {
        case .none: .none
        case .retryPrerequisites: .retryPrerequisites
        case .startNewSession: .startNewSession
        }
    }
}

extension WalletCore.ProximityRemediationAction {
    func toSwiftAction() -> ProximityRemediationAction {
        switch self {
        case .requestBluetoothPermission: return .requestBluetoothPermission
        case .requestNearbyWifiPermission: return .requestNearbyWifiPermission
        case .requestLocalNetworkPermission: return .requestLocalNetworkPermission
        case .openApplicationSettings: return .openApplicationSettings
        case .enableBluetooth: return .enableBluetooth
        case .enableWifi: return .enableWifi
        case .enableNfc: return .enableNFC
        case .useSupportedDevice: return .useSupportedDevice
        case .retry: return .retry
        }
    }
}

private extension WalletCore.ProximityError {
    func toSwiftError() -> ProximityError {
        ProximityError(
            category: category.toSwiftCategory(),
            code: code,
            message: message,
            recovery: recovery.toSwiftRecovery(),
            remediationActions: swiftArray(remediationActions, of: WalletCore.ProximityRemediationAction.self)
                .map { $0.toSwiftAction() }
        )
    }
}

private extension WalletCore.ProximityErrorCategory {
    func toSwiftCategory() -> ProximityErrorCategory {
        switch self {
        case .capability: return .capability
        case .engagement: return .engagement
        case .transport: return .transport
        case .protocol: return .protocolFailure
        case .readerAuthentication: return .readerAuthentication
        case .trust: return .trust
        case .credential: return .credential
        case .holderKey: return .holderKey
        case .applicationProfile: return .applicationProfile
        case .staleSubmission: return .staleSubmission
        case .policy: return .policy
        case .internal: return .internalFailure
        }
    }
}

private extension ProximityAction {
    func toKMPAction() -> any WalletCore.ProximityAction {
        switch self {
        case .cancel:
            return WalletCore.ProximityActionCancel()
        case let .decline(reviewID):
            return WalletCore.ProximityActionDecline(reviewId: WalletCore.ProximityReviewId(value: reviewID.value))
        case .retryPrerequisites:
            return WalletCore.ProximityActionRetryPrerequisites()
        case let .reportRemediation(action, result):
            return WalletCore.ProximityActionReportRemediation(
                action: action.toKMPAction(),
                result: result.toKMPResult()
            )
        case let .approve(reviewID, submission):
            return WalletCore.ProximityActionApprove(
                reviewId: WalletCore.ProximityReviewId(value: reviewID.value),
                submission: submission.toKMPSubmission()
            )
        }
    }
}

private extension ProximityRemediationAction {
    func toKMPAction() -> WalletCore.ProximityRemediationAction {
        switch self {
        case .requestBluetoothPermission: return .requestBluetoothPermission
        case .requestNearbyWifiPermission: return .requestNearbyWifiPermission
        case .requestLocalNetworkPermission: return .requestLocalNetworkPermission
        case .openApplicationSettings: return .openApplicationSettings
        case .enableBluetooth: return .enableBluetooth
        case .enableWifi: return .enableWifi
        case .enableNFC: return .enableNfc
        case .useSupportedDevice: return .useSupportedDevice
        case .retry: return .retry
        }
    }
}

private extension ProximityHostActionResult {
    func toKMPResult() -> WalletCore.ProximityHostActionResult {
        switch self {
        case .completed: return .completed
        case .cancelled: return .cancelled
        case .failed: return .failed
        }
    }
}

private extension WalletCore.ProximityActionResult {
    func toSwiftResult() -> ProximityActionResult {
        switch onEnum(of: self) {
        case .accepted:
            return .accepted
        case let .rejected(value):
            return .rejected(value.error.toSwiftError())
        }
    }
}

extension WalletCore.ProximityState {
    func toSwiftState() throws -> ProximityState {
        switch onEnum(of: self) {
        case let .checkingPrerequisites(value):
            return .checkingPrerequisites(value.capabilities.toSwiftCapabilities())
        case let .preparing(value):
            return .preparing(profile: value.profile.toSwiftProfile())
        case let .engagementReady(value):
            return .engagementReady(
                swiftArray(value.engagements, of: WalletCore.ProximityEngagement.self).map {
                    $0.toSwiftEngagement()
                }
            )
        case let .connecting(value):
            return .connecting(
                swiftArray(value.engagements, of: WalletCore.ProximityEngagement.self).map {
                    $0.toSwiftEngagement()
                }
            )
        case let .awaitingRequest(value):
            return .awaitingRequest(exchange: Int(value.exchange))
        case let .reviewRequired(value):
            return .reviewRequired(try value.review.toSwiftReview(), reason: value.reason.toSwiftReason())
        case let .preparationRequired(value):
            return .preparationRequired(try value.plan.toSwiftSharingPlan(), reason: value.reason.toSwiftReason())
        case let .authorizingHolderKey(value):
            return .authorizingHolderKey(value.authorization.toSwiftAuthorization())
        case let .sendingResponse(value):
            return .sendingResponse(exchange: Int(value.exchange))
        case let .awaitingNextRequest(value):
            return .awaitingNextRequest(completedExchanges: Int(value.completedExchanges))
        case let .terminating(value):
            return .terminating(exchange: Int(value.exchange))
        case let .noData(value):
            return .noData(exchange: Int(value.exchange), unsatisfiedRequest: try value.unsatisfiedRequest.toSwiftUnsatisfiedRequest())
        case let .completed(value):
            return .completed(exchanges: Int(value.exchanges), declined: value.declined, receipt: try value.receipt?.toSwiftReceipt())
        case .cancelled:
            return .cancelled
        case let .failed(value):
            return .failed(value.error.toSwiftError())
        }
    }
}

private extension WalletCore.ProximityReviewReason {
    func toSwiftReason() -> ProximityReviewReason {
        switch self {
        case .requestReceived: .requestReceived
        case .preparedSharingChanged: .preparedSharingChanged
        }
    }
}

private extension WalletCore.ProximityEngagement {
    func toSwiftEngagement() -> ProximityEngagement {
        switch onEnum(of: self) {
        case let .qr(value): return .qr(payload: value.payload)
        case .nfc: return .nfc
        }
    }
}

private extension WalletCore.ProximityHolderAuthorization {
    func toSwiftAuthorization() -> ProximityHolderAuthorization {
        ProximityHolderAuthorization(
            reviewID: ProximityReviewID(value: reviewId.value),
            exchange: Int(exchange),
            requests: swiftArray(
                requests,
                of: WalletCore.ProximityHolderAuthorizationRequest.self
            ).map { request in
                ProximityHolderAuthorizationRequest(
                    requestIndex: Int(request.requestIndex),
                    credentialID: request.credentialId,
                    deviceAuthentication: request.deviceAuthentication.toSwiftMethod()
                )
            }
        )
    }
}

private extension WalletCore.ProximityReview {
    func toSwiftReview() throws -> ProximityReview {
        try ProximityReview(
            reviewID: ProximityReviewID(value: reviewId.value),
            exchange: Int(exchange),
            documents: try swiftArray(documents, of: WalletCore.ProximityDocumentReview.self).map {
                try $0.toSwiftReview()
            },
            readerAuthentication: swiftArray(
                readerAuthentication,
                of: WalletCore.ProximityReaderAuthentication.self
            ).map { try $0.toSwiftAuthentication() },
            readerAuthenticationSummary: readerAuthenticationSummary.toSwiftSummary(),
            useCases: swiftArray(useCases, of: WalletCore.ProximityUseCase.self).map {
                $0.toSwiftUseCase()
            },
            applicationAuthorizations: try swiftArray(
                applicationAuthorizations,
                of: WalletCore.ProximityApplicationAuthorization.self
            ).map { try $0.toSwiftAuthorization() }
        )
    }
}

extension WalletCore.ProximityDocumentReview {
    func toSwiftReview() throws -> ProximityDocumentReview {
        try ProximityDocumentReview(
            requestIndex: Int(requestIndex),
            documentType: docType,
            credentialOptions: try swiftArray(
                credentialOptions,
                of: WalletCore.ProximityCredentialOption.self
            ).map { try $0.toSwiftOption() },
            requiredElements: Set(swiftSet(requiredElements, of: WalletCore.ProximityElementReference.self).map {
                try ProximityElementReference(namespace: $0.namespace, elementIdentifier: $0.elementIdentifier)
            })
        )
    }
}

private extension WalletCore.ProximityCredentialOption {
    func toSwiftOption() throws -> ProximityCredentialOption {
        try ProximityCredentialOption(
            credentialID: credentialId,
            label: label,
            issuer: issuer,
            validUntil: validUntil.toDate(),
            deviceAuthentication: deviceAuthentication.toSwiftMethod(),
            requestedElements: swiftArray(
                requestedElements,
                of: WalletCore.ProximityRequestedElement.self
            ).map { try $0.toSwiftElement() }
        )
    }
}

private extension WalletCore.ProximityDeviceAuthenticationMethod {
    func toSwiftMethod() -> ProximityDeviceAuthenticationMethod {
        switch self {
        case .signature: return .signature
        case .mac: return .mac
        }
    }
}

private extension WalletCore.ProximityApplicationDocumentRequest {
    func toSwiftRequest() throws -> ProximityApplicationDocumentRequest {
        try ProximityApplicationDocumentRequest(
            requestIndex: Int(requestIndex),
            documentType: docType,
            requestedElements: swiftArray(
                requestedElements,
                of: WalletCore.ProximityRequestedElement.self
            ).map { try $0.toSwiftElement() }
        )
    }
}

internal extension WalletCore.ProximityUnsatisfiedRequest {
    func toSwiftUnsatisfiedRequest() throws -> ProximityUnsatisfiedRequest {
        try ProximityUnsatisfiedRequest(documents: swiftArray(documents, of: WalletCore.ProximityUnsatisfiedDocument.self).map { document in
            try ProximityUnsatisfiedDocument(
                requestIndex: Int(document.requestIndex),
                documentType: document.docType,
                requestedElements: swiftArray(document.requestedElements, of: WalletCore.ProximityRequestedElement.self)
                    .map { try $0.toSwiftElement() }
            )
        })
    }
}

private extension WalletCore.ProximityRequestedElement {
    func toSwiftElement() throws -> ProximityRequestedElement {
        try ProximityRequestedElement(
            namespace: namespace,
            elementIdentifier: elementIdentifier,
            intentToRetain: intentToRetain,
            satisfiesRequestedElements: swiftArray(
                satisfiesRequestedElements,
                of: WalletCore.ProximityElementReference.self
            ).map { try ProximityElementReference(namespace: $0.namespace, elementIdentifier: $0.elementIdentifier) }
        )
    }
}

private extension WalletCore.ProximityReaderAuthentication {
    func toSwiftAuthentication() throws -> ProximityReaderAuthentication {
        let result: ProximityReaderAuthenticationOutcome
        switch onEnum(of: outcome) {
        case .absent: result = .absent
        case let .malformed(value): result = .malformed(reason: value.reason)
        case let .invalid(value): result = .invalid(reason: value.reason)
        case let .valid(value):
            let trust = value.trust
            result = .valid(try ProximityReaderTrustDecision(
                state: trust.state.toSwiftTrust(),
                certificatePath: trust.certificatePath.toSwiftPath(),
                revocation: trust.revocation.toSwiftRevocation(),
                rical: trust.rical.toSwiftRICAL(),
                displayName: trust.displayName,
                reason: trust.reason
            ))
        }
        return ProximityReaderAuthentication(
            scope: scope.toSwiftScope(),
            authenticationIndex: Int(authenticationIndex),
            outcome: result
        )
    }
}

private extension WalletCore.ProximityReaderAuthenticationSummary {
    func toSwiftSummary() -> ProximityReaderAuthenticationSummary {
        switch self {
        case .absent: return .absent
        case .malformed: return .malformed
        case .invalid: return .invalid
        case .revoked: return .revoked
        case .partial: return .partial
        case .validButUntrusted: return .validButUntrusted
        case .trusted: return .trusted
        }
    }
}

private extension WalletCore.ProximityReaderTrustState {
    func toSwiftTrust() -> ProximityReaderTrustState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .validButUntrusted: return .validButUntrusted
        case .revoked: return .revoked
        case .trusted: return .trusted
        }
    }
}

private extension WalletCore.ProximityReaderCertificatePathState {
    func toSwiftPath() -> ProximityReaderCertificatePathState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .unknownAuthority: return .unknownAuthority
        case .invalid: return .invalid
        case .valid: return .valid
        }
    }
}

private extension WalletCore.ProximityReaderRevocationState {
    func toSwiftRevocation() -> ProximityReaderRevocationState {
        switch self {
        case .notChecked: return .notChecked
        case .good: return .good
        case .revoked: return .revoked
        case .indeterminate: return .indeterminate
        }
    }
}

private extension WalletCore.ProximityRicalState {
    func toSwiftRICAL() -> ProximityRICALState {
        switch self {
        case .notEvaluated: return .notEvaluated
        case .unavailable: return .unavailable
        case .invalid: return .invalid
        case .noMatchingAuthority: return .noMatchingAuthority
        case .matched: return .matched
        }
    }
}

private extension WalletCore.ProximityUseCase {
    func toSwiftUseCase() -> ProximityUseCase {
        ProximityUseCase(
            index: Int(index),
            mandatory: mandatory,
            documentRequestIndices: swiftArray(documentRequestIndices, of: KotlinInt.self).map {
                Int($0.int32Value)
            },
            purposeHints: swiftArray(purposeHints, of: WalletCore.ProximityPurposeHint.self).map {
                ProximityPurposeHint(
                    type: $0.type,
                    code: Int($0.code),
                    readerAsserted: $0.readerAsserted
                )
            }
        )
    }
}

private extension WalletCore.ProximityApplicationAuthorization {
    func toSwiftAuthorization() throws -> ProximityApplicationAuthorization {
        let digest = try decodedBase64URL(resultBindingDigestBase64Url, context: "application binding digest")
        return try ProximityApplicationAuthorization(
            profileID: profileId,
            displayTitle: displayTitle,
            details: swiftArray(
                details,
                of: WalletCore.ProximityApplicationAuthorizationDetail.self
            ).map { try ProximityApplicationAuthorizationDetail(id: $0.id, label: $0.label, value: $0.value) },
            compatibleCredentialIDs: swiftSet(compatibleCredentialIds, of: String.self),
            deviceSignedElements: try swiftArray(
                deviceSignedElements,
                of: WalletCore.ProximityDeviceSignedElement.self
            ).map {
                try ProximityDeviceSignedElement(
                    credentialID: $0.credentialId,
                    namespace: $0.namespace,
                    elementIdentifier: $0.elementIdentifier,
                    valueCBOR: try decodedBase64URL($0.valueCborBase64Url, context: "device-signed value")
                )
            },
            resultBindingDigest: digest
        )
    }
}

extension KotlinInstant {
    func toDate() -> Date {
        Date(timeIntervalSince1970: TimeInterval(epochSeconds) + TimeInterval(nanosecondsOfSecond) / 1_000_000_000)
    }
}

extension Data {
    init?(base64URLEncoded value: String) {
        var base64 = value.replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        base64.append(String(repeating: "=", count: (4 - base64.count % 4) % 4))
        self.init(base64Encoded: base64)
    }

    func base64URLEncodedString() -> String {
        base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}

private func decodedBase64URL(_ value: String, context: String) throws -> Data {
    guard let data = Data(base64URLEncoded: value) else {
        throw WalletError.internalFailure("Wallet core returned an invalid \(context)")
    }
    return data
}

private func swiftSet<T: Hashable>(_ value: Any, of type: T.Type) -> Set<T> {
    if let values = value as? Set<T> {
        return values
    }
    if let values = value as? NSSet {
        return Set(values.compactMap { $0 as? T })
    }
    return []
}

private extension Waltid_openid4vc_walletPreparedPaymentConsent {
    func toSwiftPaymentConsent() -> PaymentConsent {
        PaymentConsent(revision: revision, locale: payment.locale, title: payment.title, securityHint: payment.securityHint,
            affirmativeAction: payment.affirmativeAction, denialAction: payment.denialAction,
            requiresUnsignedRequestWarning: requiresUnsignedRequestWarning,
            fields: swiftArray(payment.fields, of: Waltid_openid4vc_walletPaymentConsentField.self).map { field in
                let placement: PaymentConsentFieldPlacement
                switch field.placement {
                case .prominent: placement = .prominent
                case .main: placement = .main
                case .details: placement = .details
                case .omitted: placement = .omitted
                }
                return PaymentConsentField(label: field.label, description: field.descriptionText, value: field.value,
                    placement: placement, path: swiftArray(field.path, of: String.self))
            })
    }
}

private extension Waltid_openid4vc_walletPaymentConsentFailure {
    func toSwiftPaymentFailure() -> PaymentConsentFailure {
        switch self {
        case .untrustedCredential: return .untrustedCredential
        case .metadataUnavailable: return .metadataUnavailable
        case .invalidMetadata: return .invalidMetadata
        case .integrityMismatch: return .integrityMismatch
        case .unsupportedSchema: return .unsupportedSchema
        case .unsupportedPayment: return .unsupportedPayment
        case .invalidPayment: return .invalidPayment
        case .missingTranslation: return .missingTranslation
        case .consentRequired: return .consentRequired
        case .staleConsent: return .staleConsent
        }
    }
}

#endif
