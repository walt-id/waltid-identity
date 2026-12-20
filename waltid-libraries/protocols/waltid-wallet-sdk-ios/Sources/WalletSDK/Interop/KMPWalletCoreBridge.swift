import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

final class KMPWalletCoreBridge: WalletCoreBridge, @unchecked Sendable {
    let bridge: WalletSdkBridge
    var signingIdentityCore: any SigningIdentityCore { KMPSigningIdentityCore(bridge: bridge) }
    init(bridge: WalletSdkBridge) { self.bridge = bridge }

    init(configuration: WalletConfiguration) async throws {
        WalletCoreRuntime.initializeIfNeeded()
        let result = try await WalletSdkBridgeFactory(
            nfcHostPlatformAdapter: nfcHost
        ).create(
            configuration: configuration.toKMPConfiguration()
        )
        self.bridge = try Self.successValue(result, as: WalletSdkBridge.self, operation: "create wallet bridge")
    }

    var events: AsyncStream<WalletEvent> {
        AsyncStream(bufferingPolicy: .bufferingNewest(32)) { continuation in
            let task = Task { [self] in
                let flow = SkieSwiftFlow<WalletCore.WalletEvent>(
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
                effectivePolicy: try policy.toSwiftAuthorizationPolicy(),
                reuseEnforcement: reuseEnforcement.toSwiftAuthorizationReuseEnforcement(),
                timeoutValidation: timeoutValidation.toSwiftAuthorizationTimeoutValidation()
            )
        case (true, let policy?, nil, nil, nil):
            guard (policy.timeoutSeconds?.intValue ?? 0) == 0 else {
                throw WalletError.internalFailure("Timed key authorization preflight lacks timeout metadata")
            }
            return .supported(
                effectivePolicy: try policy.toSwiftAuthorizationPolicy(),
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
        return try requiredBridgeArray(Self.successAnyValue(result, operation: "create issuance holder keys"), of: WalletCore.IssuanceHolderBinding.self)
            .map { IssuanceHolderBinding(keyID: $0.keyId, did: $0.did) }
    }

    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState {
        let result = try await bridge.issuanceReviewState(sessionId: sessionID.rawValue)
        let state = try Self.successValue(result, as: Waltid_openid4vc_walletWalletIssuanceReviewState.self,
            operation: "read issuance review state")
        switch state {
        case .editable: return .editable
        case .accepted: return .accepted
        default: return .unavailable
        }
    }

    func recentIssuanceResults(sessionID: IssuanceSessionID) async throws -> [IssuanceReceipt] {
        let result = try await bridge.recentIssuanceResults(sessionId: sessionID.rawValue)
        return try requiredBridgeArray(Self.successAnyValue(result, operation: "read issuance results"),
            of: Waltid_openid4vc_walletWalletIssuanceReceipt.self).map { try $0.toSwiftReceipt() }
    }

    func listDeferredIssuance() async throws -> [DeferredCredential] {
        let result = try await bridge.listDeferredIssuance()
        return try requiredBridgeArray(Self.successAnyValue(result, operation: "list deferred issuance"),
            of: Waltid_openid4vc_walletWalletIssuanceContinuation.self).map { try $0.toSwiftDeferredCredential() }
    }

    func startIssuance(request: IssuanceRequest) async throws -> IssuanceOfferReview {
        let result = try await bridge.startIssuance(
            request: WalletCore.IssuanceRequest(
                offer: WalletCore.CredentialOfferInputUri(value: request.offer.absoluteString),
                keyId: request.keyID,
                did: request.did,
                keyPolicy: request.keyPolicy.toKMPSigningIdentityPolicy()
            )
        )
        let value = try Self.successValue(
            result,
            as: Waltid_openid4vc_walletWalletIssuanceOfferReview.self,
            operation: "start issuance"
        )
        return try value.toSwiftOfferReview()
    }

    func resumeIssuance(id: IssuanceSessionID) async throws -> IssuanceOfferReview? {
        let result = try await bridge.resumeIssuance(sessionId: id.rawValue)
        let lookup = try Self.successValue(result, as: WalletBridgeIssuanceLookup.self, operation: "resume issuance")
        return try lookup.session?.toSwiftOfferReview()
    }

    func beginAuthorizationIssuance(sessionID: String, registration: IssuanceClientRegistration, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceAuthorization {
        let result = try await bridge.beginAuthorizationIssuance(sessionId: sessionID,
            registration: WalletCore.IssuanceClientRegistration(clientId: registration.clientID,
                redirectUri: registration.redirectURI.absoluteString,
                dedicatedAuthorizationServer: registration.dedicatedAuthorizationServer),
            credentials: try credentials?.map { try $0.toKMPSelection() })
        let value = try Self.successValue(
            result,
            as: Waltid_openid4vc_walletWalletIssuanceAuthorization.self,
            operation: "begin authorization issuance"
        )
        return try value.toSwiftIssuanceAuthorization()
    }

    func continuePreAuthorizedIssuance(
        sessionID: String,
        clientID: String?,
        transactionCode: String?,
        credentials: [IssuanceCredentialSelection]?
    ) async throws -> IssuanceOutcome {
        let result = try await bridge.continuePreAuthorizedIssuance(
            sessionId: sessionID,
            clientId: clientID,
            transactionCode: transactionCode,
            credentials: try credentials?.map { try $0.toKMPSelection() }
        )
        return try Self.issuanceOutcome(result, operation: "continue pre-authorized issuance")
    }

    func completeAuthorization(
        _ authorizationID: String,
        callback: URL
    ) async throws -> IssuanceOutcome {
        let result = try await bridge.completeAuthorization(
            authorizationId: authorizationID,
            callbackUri: callback.absoluteString
        )
        return try Self.issuanceOutcome(result, operation: "complete issuance authorization")
    }

    func pendingIssuanceSigning(id: IssuanceSessionID) async throws -> IssuanceSigningReview? {
        let result = try await bridge.pendingIssuanceSigning(sessionId: id.rawValue)
        let lookup = try Self.successValue(result, as: WalletBridgeSigningLookup.self, operation: "review pending signing")
        return try lookup.review?.toSwiftSigningReview()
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

    func discardDeferredIssuance(deferredCredentialID: String) async throws {
        let result = try await bridge.discardDeferredIssuance(deferredCredentialId: deferredCredentialID)
        _ = try Self.successAnyValue(result, operation: "discard deferred issuance")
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
            binding: binding, crossProcessAccess: crossProcessAccess?.toKMP(), maxItems: maxItems,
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
        let result = try await bridge.credentialsWithStatus()
        return try requiredBridgeArray(Self.successAnyValue(result, operation: "list credentials"),
                                       of: WalletBridgeCredentialRead.self).map { try $0.toSwiftCredential() }
    }

    func credentialSummaries() async throws -> [CredentialSummary] {
        let result = try await bridge.credentialSummaries()
        return try requiredBridgeArray(Self.successAnyValue(result, operation: "list credential summaries"),
                                       of: WalletCore.CredentialSummary.self).map { $0.toSwiftSummary() }
    }

    func credential(id: String) async throws -> Credential? {
        let result = try await bridge.credentialWithStatus(credentialId: id)
        guard let value = try Self.successOptionalValue(result, operation: "read credential") else { return nil }
        guard let read = value as? WalletBridgeCredentialRead else {
            throw WalletError.internalFailure("Unexpected credential detail result")
        }
        return try read.toSwiftCredential()
    }

    func deleteCredential(id: String) async throws -> Bool {
        let result = try await bridge.deleteCredential(credentialId: id)
        let value = try Self.successAnyValue(result, operation: "delete credential")
        if let flag = value as? KotlinBoolean {
            return flag.boolValue
        }
        if let flag = value as? Bool {
            return flag
        }
        throw WalletError.internalFailure("Unexpected delete credential result type: \(type(of: value))")
    }

    func deleteLocalData() async throws {
        let result = try await bridge.deleteWallet()
        _ = try Self.successAnyValue(result, operation: "delete local wallet data")
    }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        let result = try await bridge.previewPresentation(requestUrl: request.absoluteString)
        let value = try Self.successValue(
            result,
            as: WalletCore.PresentationPreviewResult.self,
            operation: "preview presentation"
        )

        return try await value.toSwiftPreviewResult { [self] handle in
            _ = try? await Task { try await self.bridge.discardPresentationPreview(previewHandle: handle) }.value
        }
    }

    func retainPresentation(
        previewHandle: PresentationPreviewHandle,
        selection: PresentationSelection,
        did: String?, owner: Wallet
    ) async throws -> PresentationReview {
        let result = try await bridge.reviewPresentation(
            previewHandle: WalletCore.PresentationPreviewHandle(value: previewHandle.value),
            selection: selection.toKMP(),
            did: did
        )
        let value = try Self.successValue(result, as: WalletBridgePresentationReview.self, operation: "review presentation")
        let claims = value.claims.toSwiftClaims()
        let statuses = try decodeCredentialStatusSnapshot(value.statusJson).credentials
        let transactions = try requiredBridgeArray(value.transactions, of: WalletCore.ReviewedTransaction.self).map {
            ReviewedTransaction(type: $0.type, displayName: $0.displayName,
                authorizer: .init(queryID: $0.authorizer.queryId, credentialID: $0.authorizer.credentialId),
                detailsJSON: $0.detailsJson, payment: try $0.payment?.toSwiftPaymentConsent(),
                isMdocPayment: $0.isMdocPayment, requiresUnsignedRequestWarning: $0.requiresUnsignedRequestWarning)
        }
        return PresentationReview(claims: claims, statuses: statuses, transactions: transactions, owner: owner) { [self] in
            let result = try await bridge.submitReviewedPresentation(review: value)
            return try Self.successValue(result, as: WalletCore.PresentationResult.self, operation: "submit reviewed presentation").toSwiftPresentationResult()
        }
    }

    func rejectPresentation(
        previewHandle: PresentationPreviewHandle,
        error: PresentationErrorCode?,
        errorDescription: String?
    ) async throws -> PresentationResult {
        let result = try await bridge.rejectPresentation(
            previewHandle: WalletCore.PresentationPreviewHandle(value: previewHandle.value),
            errorCode: error?.toKMPErrorCode(),
            errorDescription: errorDescription
        )
        let value = try Self.successValue(
            result,
            as: WalletCore.PresentationResult.self,
            operation: "reject presentation"
        )

        return try value.toSwiftPresentationResult()
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        let result = try await bridge.discardPresentationPreview(
            previewHandle: WalletCore.PresentationPreviewHandle(value: previewHandle.value)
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

    func refreshDigitalCredentialRegistration() async throws -> CredentialRegistrationResult {
        try Self.registrationResult(await bridge.refreshDigitalCredentialRegistration(), operation: "refresh digital credential registration")
    }

    func withdrawDigitalCredentialRegistration() async throws -> CredentialRegistrationResult {
        try Self.registrationResult(await bridge.withdrawDigitalCredentialRegistration(), operation: "withdraw digital credential registration")
    }

    private static func registrationResult(
        _ result: any WalletBridgeResult,
        operation: String
    ) throws -> CredentialRegistrationResult {
        switch try successAnyValue(result, operation: operation) {
        case let applied as WalletCore.CredentialRegistrationResultApplied:
            return .applied(entryCount: Int(applied.entryCount))
        case let saved as WalletCore.CredentialRegistrationResultProjectionSaved:
            return .projectionSaved(entryCount: Int(saved.entryCount), unavailableReason: saved.reason)
        case let unavailable as WalletCore.CredentialRegistrationResultUnavailable:
            return .unavailable(reason: unavailable.reason)
        default:
            throw WalletError.internalFailure("Unrecognized credential registration result")
        }
    }

    func digitalCredentialCapabilities() -> DigitalCredentialCapabilities {
        bridge.digitalCredentialCapabilities().toSwiftCapabilities()
    }

    func discardAnnexCPreview(requestID: String) async throws {
        let result = try await bridge.discardAnnexCPreview(requestId: requestID)
        _ = try Self.successAnyValue(result, operation: "discard Annex C preview")
    }

    func previewAnnexCPresentation(
        parsedRequest: AnnexCParsedRequest,
        verifiedOrigin: String,
        selectedRegistryEntryIDs: [String]
    ) async throws -> AnnexCPresentationPreview {
        let result = try await bridge.previewAnnexCPresentation(
            request: WalletCore.AnnexCRequest(
                parsedRequest: parsedRequest.toKMPParsedRequest(),
                verifiedOrigin: verifiedOrigin,
                selectedRegistryEntryIds: selectedRegistryEntryIDs,
                rawRequest: nil
            )
        )
        return try Self.successValue(
            result,
            as: WalletCore.AnnexCPreview.self,
            operation: "preview Annex C presentation"
        ).toSwiftPreview()
    }

    func submitStatusReviewedAnnexCPresentation(_ submission: AnnexCSubmission, reviewedStatus: [String: String]) async throws -> DigitalCredentialResponse {
        let result = try await bridge.submitStatusReviewedAnnexCPresentation(
            submission: submission.toKMPSubmission(),
            reviewedStatus: reviewedStatus
        )
        let value = try Self.successValue(
            result,
            as: WalletCore.DigitalCredentialResponse.self,
            operation: "submit Annex C presentation"
        )
        return DigitalCredentialResponse(protocolIdentifier: value.protocol, dataJSON: value.dataJson)
    }

    func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse {
        let result = try await bridge.submitAnnexCPresentation(
            submission: submission.toKMPSubmission()
        )
        let value = try Self.successValue(
            result,
            as: WalletCore.DigitalCredentialResponse.self,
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

    private let nfcHost = IOSNfcHostPlatformAdapter()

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

    static func successOptionalValue(_ result: any WalletBridgeResult, operation: String) throws -> Any? {
        if let failure = result as? WalletBridgeResultFailure {
            throw failure.error.toSwiftWalletError()
        }
        guard let success = result as? WalletBridgeResultSuccess<AnyObject> else {
            throw WalletError.internalFailure("Unexpected \(operation) result wrapper: \(type(of: result))")
        }
        return success.value
    }
}


private extension PresentationSelection {
    func toKMP() -> WalletCore.PresentationSelection {
        WalletCore.PresentationSelection(
            credentials: credentials.map { WalletCore.PresentationCredentialSelection(queryId: $0.queryID, credentialId: $0.credentialID) },
            disclosures: disclosures?.map { WalletCore.PresentationDisclosureSelection(queryId: $0.queryID, credentialId: $0.credentialID, path: $0.path) }
        )
    }
}

#endif
