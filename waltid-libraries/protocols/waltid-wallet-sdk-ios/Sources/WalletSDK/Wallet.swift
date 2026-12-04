import Foundation
#if os(iOS)
import IdentityDocumentServices
#endif

/// Actor-isolated entry point for the walt.id wallet SDK on iOS.
///
/// Create one wallet actor per app-level wallet identity. The actor serializes
/// calls into the Kotlin Multiplatform wallet core and exposes native Swift
/// models and errors to app code.
@available(macOS 10.15, *)
public actor Wallet {
    /// Configuration used to create this wallet.
    public let configuration: WalletConfiguration
    private let bridge: any WalletCoreBridge

    /// Creates a wallet with the provided configuration.
    ///
    /// - Parameter configuration: Wallet identity, default key type, and
    ///   optional attestation settings used by the underlying wallet core.
    /// - Throws: ``WalletError/internalFailure(_:)`` when the wallet core
    ///   bridge cannot be created.
    public init(configuration: WalletConfiguration = .init()) async throws {
        self.configuration = configuration
        self.bridge = try await DefaultWalletCoreBridgeFactory.makeBridge(configuration: configuration)
    }

    init(
        configuration: WalletConfiguration = .init(),
        bridge: any WalletCoreBridge
    ) {
        self.configuration = configuration
        self.bridge = bridge
    }

    /// Signing identity creation and recovery. Options are issued and validated by the shared core.
    public var signingIdentity: SigningIdentityManager { SigningIdentityManager(core: bridge.signingIdentityCore) }

    /// Emits wallet issuance and presentation progress events.
    ///
    /// The stream is backed by the wallet core event flow. Iteration ends when
    /// the underlying flow completes or when the consuming task is cancelled.
    public var events: AsyncStream<WalletEvent> {
        bridge.events
    }

    /// Initial and current credential-status snapshots, with a single buffered latest value.
    ///
    /// Observation performs no issuer requests. Cancelling iteration releases the native collector.
    public var credentialStatuses: AsyncThrowingStream<CredentialStatusSnapshot, Error> { bridge.credentialStatuses }

    /// Reads local status without rebuilding credential artwork or requesting issuer data.
    public func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot { try await bridge.credentialStatusSnapshot() }

    /// Loads the foreground opt-in for an existing managed wallet. Unsupported stores return nil.
    public func credentialStatusMaintenanceEnrollment() async throws -> CredentialStatusMaintenanceEnrollment? {
        try await bridge.credentialStatusMaintenanceEnrollment()
    }

    /// Changes the opt-in after foreground authorization. Store the returned binding only in app-private state.
    /// - Parameter preference: The new maintenance preference to commit to the managed wallet.
    public func setCredentialStatusMaintenance(_ preference: CredentialStatusMaintenancePreference) async throws -> CredentialStatusMaintenanceEnrollment? {
        try await bridge.setCredentialStatusMaintenance(preference)
    }

    /// Reconciles the current wallet's enrollment with the app's automatic-check setting.
    /// - Parameters:
    ///   - automaticChecks: Whether the holder enabled automatic status checks.
    ///   - resumePaused: Pass true only after the holder explicitly re-enables automatic checks.
    /// - Returns: The wallet's updated enrollment, or nil when the store cannot enroll.
    public func reconcileCredentialStatusMaintenance(
        automaticChecks: Bool, resumePaused: Bool = false
    ) async throws -> CredentialStatusMaintenanceEnrollment? {
        try await bridge.reconcileCredentialStatusMaintenance(automaticChecks: automaticChecks, resumePaused: resumePaused)
    }

    /// Asks active readers to reconcile observations another handle committed. This is a local read.
    public func invalidateCredentialStatusSnapshot() async throws {
        try await bridge.invalidateCredentialStatusSnapshot()
    }

    /// Acknowledges the displayed version so a newer notice for the same credential stays pending.
    /// - Parameters:
    ///   - credentialID: The stored credential ID from the displayed notice.
    ///   - version: The opaque version from the displayed notice.
    public func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws {
        try await bridge.acknowledgeCredentialStatusNotice(credentialID: credentialID, version: version)
    }

    /// Runs one due-only pass against an enrolled existing wallet without creating a Wallet instance.
    /// Supply the original storage namespace and cancel this async operation when the host's execution window expires.
    /// - Parameters:
    ///   - binding: The opaque grant returned when the managed wallet was enrolled.
    ///   - crossProcessAccess: The App Group and Keychain access group used to create the wallet, if configured.
    ///   - maxItems: The maximum number of credentials to process in this pass.
    ///   - budget: The execution budget for the maintenance pass, in seconds.
    public static func refreshDueStatusesForExistingWallet(
        binding: String, crossProcessAccess: WalletCrossProcessAccess? = nil,
        maxItems: Int = 25, budget: TimeInterval = 20
    ) async throws -> CredentialStatusMaintenanceResult {
        guard (1...1000).contains(maxItems), let milliseconds = Int64(exactly: (budget * 1000).rounded(.down)), milliseconds > 0 else {
            throw WalletError.invalidInput("Invalid background status work limit")
        }
        #if canImport(WalletCore) && os(iOS)
        return try await KMPWalletCoreBridge.refreshDueStatusesForExistingWallet(
            binding: binding, crossProcessAccess: crossProcessAccess, maxItems: Int32(maxItems),
            timeoutMilliseconds: milliseconds
        )
        #else
        return .ineligible
        #endif
    }


    /// Explicitly checks wallet-owned credentials; omitted IDs select all stored credentials.
    ///
    /// Force bypasses freshness reuse for eligible checks; validity, backoff and execution limits still apply.
    /// Per-credential failures and deferred work are returned
    /// without discarding other results; the status stream also updates as work completes.
    /// - Parameters:
    ///   - ids: Stored credential IDs to check, or nil to select all stored credentials.
    ///   - force: Whether to require network revalidation instead of reusing fresh evidence.
    /// - Returns: Independent per-credential outcomes, including deferred or failed checks.
    public func refreshCredentialStatuses(ids: [String]? = nil, force: Bool = false) async throws -> [CredentialStatusRefreshResult] {
        try await bridge.refreshCredentialStatuses(ids: ids, force: force)
    }

    /// Closes this instance and its status work while preserving persisted wallet data.
    /// A reopened wallet with the same ID in this process can continue a pending OpenID4VP review.
    /// Call `discardPresentationPreview(_:)` when dismissing the review to release it immediately.
    public func close() async throws { try await bridge.close() }

    /// Checks whether a key-use authorization request is supported without creating a key.
    ///
    /// - Parameters:
    ///   - keyType: Algorithm to check; defaults to the identity algorithm, P-256.
    ///   - policy: Optional authorization policy override. When omitted, the configured default is used.
    public func keyUseAuthorizationPreflight(
        keyType: WalletKeyType = .secp256r1,
        policy: WalletKeyUseAuthorizationPolicy? = nil
    ) async throws -> WalletKeyUseAuthorizationPreflight {
        try await bridge.keyUseAuthorizationPreflight(
            keyType: keyType,
            policy: policy ?? configuration.defaultKeyUseAuthorizationPolicy
        )
    }

    /// Explicitly creates holder keys without replacing the active signing identity.
    ///
    /// - Parameters:
    ///   - count: Number of holder keys to create.
    ///   - keyType: Cryptographic key type supported by the issuer.
    ///   - didMethod: Pass a method such as "key" to create holder DIDs. The default creates keys only.
    ///   - policy: Key authorization policy; omission uses the wallet configuration.
    /// - Returns: Bindings suitable for explicit credential selections.
    /// - Throws: ``WalletError`` if creation fails; the core cleans up a partially created batch.
    public func createIssuanceHolderKeys(
        count: Int,
        keyType: WalletKeyType = .secp256r1,
        didMethod: String? = nil,
        policy: WalletKeyUseAuthorizationPolicy? = nil
    ) async throws -> [IssuanceHolderBinding] {
        try await bridge.createIssuanceHolderKeys(count: count, keyType: keyType, didMethod: didMethod,
            policy: policy ?? configuration.defaultKeyUseAuthorizationPolicy)
    }

    /// Starts a typed pre-authorized or authorization-code issuance session.
    ///
    /// - Parameter request: Offer, callback, client, and holder-binding configuration.
    /// - Returns: A validated session with a typed offer preview.
    /// - Throws: ``WalletError`` when offer resolution, metadata validation, or key selection fails.
    public func startIssuance(_ request: IssuanceRequest) async throws -> IssuanceSession {
        try await bridge.startIssuance(request: request)
    }

    /// Starts the authorization-code browser request for an accepted issuance session.
    ///
    /// Offer resolution and local review do not create authorization-server state. Call this
    /// method only after the user accepts an authorization-code offer, then open the returned URL
    /// in the browser and deliver the callback to ``continueAuthorizationIssuance(sessionID:callbackURI:)``.
    ///
    /// - Parameters:
    ///   - sessionID: Opaque identifier returned by ``startIssuance(_:)``.
    ///   - credentials: On first acceptance, omission requests one instance per offered configuration.
    /// - Returns: Browser authorization data, including the callback binding and PKCE state.
    /// - Throws: The original setup error. If ``canResumeAuthorizationSetup(sessionID:)`` returns true,
    ///   retry with just the session ID. Start a new session to change the selection.
    public func beginAuthorizationIssuance(sessionID: String, credentials: [IssuanceCredentialSelection]? = nil) async throws -> IssuanceAuthorization {
        try await bridge.beginAuthorizationIssuance(sessionID: sessionID, credentials: credentials)
    }

    /// Whether browser setup can reuse this session's accepted holders after a failure or reopening.
    /// A retry can still fail or the session can expire.
    ///
    /// - Parameter sessionID: Opaque identifier returned by ``startIssuance(_:)``.
    public func canResumeAuthorizationSetup(sessionID: String) async throws -> Bool {
        try await bridge.canResumeAuthorizationSetup(sessionID: sessionID)
    }

    /// Continues a reviewed pre-authorized issuance session.
    ///
    /// - Parameters:
    ///   - sessionID: Opaque identifier returned by ``startIssuance(_:)``.
    ///   - transactionCode: Separately delivered transaction code when required by the offer.
    ///   - credentials: Defaults to one instance per offered configuration. On a transaction-code
    ///     retry, you must omit this argument. Start a new session to change holders.
    /// - Returns: A typed stored, deferred, cancelled, or failed outcome.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func continuePreAuthorizedIssuance(
        sessionID: String,
        transactionCode: String? = nil,
        credentials: [IssuanceCredentialSelection]? = nil
    ) async throws -> IssuanceOutcome {
        try await bridge.continuePreAuthorizedIssuance(
            sessionID: sessionID,
            transactionCode: transactionCode,
            credentials: credentials
        )
    }

    /// Strictly validates and consumes a browser authorization callback.
    ///
    /// - Parameters:
    ///   - sessionID: Opaque identifier returned by ``startIssuance(_:)``.
    ///   - callbackURI: Complete callback URI received from the browser session.
    /// - Returns: A typed stored, deferred, cancelled, or failed outcome.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func continueAuthorizationIssuance(
        sessionID: String,
        callbackURI: URL
    ) async throws -> IssuanceOutcome {
        try await bridge.continueAuthorizationIssuance(sessionID: sessionID, callbackURI: callbackURI)
    }

    /// Approves only the remaining proof using the original selection and holder keys.
    ///
    /// - Parameter sessionID: Identifier of the original issuance session awaiting signing approval.
    public func retryIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome {
        try await bridge.retryIssuanceSigning(sessionID: sessionID)
    }

    /// Declines the remaining proofs and preserves earlier deliveries.
    ///
    /// - Parameter sessionID: Identifier of the original issuance session awaiting signing approval.
    /// - Returns: A cancelled outcome or a typed failure if the wallet could not confirm the decline.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func declineIssuanceSigning(sessionID: String) async throws -> IssuanceOutcome {
        try await bridge.declineIssuanceSigning(sessionID: sessionID)
    }

    /// Cancels an active issuance session and removes its deferred continuations.
    ///
    /// - Parameter sessionID: Opaque identifier of the session to cancel.
    /// - Returns: A cancelled outcome, or a typed failure for an invalid session.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func cancelIssuance(sessionID: String) async throws -> IssuanceOutcome {
        try await bridge.cancelIssuance(sessionID: sessionID)
    }

    /// Lists retained deferred operations after an interrupted flow or wallet recreation.
    ///
    /// - Returns: Opaque deferred handles without token or private-key material.
    /// - Throws: ``WalletError`` if the protected continuation store cannot be read.
    public func listDeferredIssuance() async throws -> [DeferredCredential] {
        try await bridge.listDeferredIssuance()
    }

    /// Reports OpenID4VCI `credential_deleted` for a credential the holder rejected instead of storing.
    ///
    /// Isolated fetch (`storeInWallet=false`) returns the notification identifier to pass here with
    /// the same access token. Delivery is Bearer-only and best-effort.
    ///
    /// - Parameters:
    ///   - notificationID: OpenID4VCI `notification_id` from the credential response.
    ///   - accessToken: Access token used to obtain the credential.
    ///   - credentialIssuerBaseURL: Issuer identifier used to resolve `notification_endpoint` when
    ///     `notificationEndpoint` is omitted.
    ///   - notificationEndpoint: Explicit OpenID4VCI notification endpoint, when already known.
    ///   - eventDescription: Optional issuer-facing description.
    /// - Throws: ``WalletError`` when the SDK bridge cannot deliver the notification request.
    public func rejectIssuedCredential(
        notificationID: String,
        accessToken: String,
        credentialIssuerBaseURL: URL? = nil,
        notificationEndpoint: URL? = nil,
        eventDescription: String? = nil
    ) async throws {
        try await bridge.rejectIssuedCredential(
            notificationID: notificationID,
            accessToken: accessToken,
            credentialIssuerBaseURL: credentialIssuerBaseURL,
            notificationEndpoint: notificationEndpoint,
            eventDescription: eventDescription
        )
    }

    /// Polls a deferred credential operation without exposing its access material.
    ///
    /// - Parameter deferredCredentialID: Opaque identifier returned in a deferred outcome.
    /// - Returns: A stored, still-deferred, or failed outcome.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func resumeDeferredIssuance(deferredCredentialID: String) async throws -> IssuanceOutcome {
        try await bridge.resumeDeferredIssuance(deferredCredentialID: deferredCredentialID)
    }

    /// Lists credentials currently known to the wallet.
    ///
    /// - Returns: Credential metadata currently stored by the wallet.
    /// - Throws: ``WalletError`` when local storage cannot be read.
    public func credentials() async throws -> [Credential] {
        try await bridge.credentials()
    }

    /// Lists card metadata without reading full signed payloads from an indexed mobile store.
    public func credentialSummaries() async throws -> [CredentialSummary] {
        try await bridge.credentialSummaries()
    }

    /// Reads the full credential and its local status when opening a detail view.
    /// - Parameter id: The stored credential identifier.
    public func credential(id: String) async throws -> Credential? {
        try await bridge.credential(id: id)
    }

    /// Removes one stored credential by wallet-local identifier.
    ///
    /// - Parameter id: Stable wallet-local credential identifier.
    /// - Returns: `true` when the credential was removed.
    /// - Throws: ``WalletError`` when local storage cannot be updated.
    public func deleteCredential(id: String) async throws -> Bool {
        try await bridge.deleteCredential(id: id)
    }

    /// Deletes wallet-local state and managed persistence material.
    ///
    /// - Throws: ``WalletError`` when local wallet material cannot be deleted.
    public func deleteLocalData() async throws {
        try await bridge.deleteLocalData()
    }

    /// Presents credentials for an OpenID4VP request URL.
    ///
    /// This immediate submission API is intended for callers that already handled
    /// request review and user consent. Apps that need to display verifier
    /// details, credential choices, selective disclosures, or transaction data
    /// should use ``previewPresentation(request:)`` followed by an action with its preview handle.
    ///
    /// - Parameters:
    ///   - request: OpenID4VP authorization request URL received by the app.
    ///   - did: Optional holder DID for this request. With automatic selection enabled,
    ///     omit it to let each bound credential use its matching registered DID.
    ///   - runPolicies: Optional policy execution override for presentation.
    /// - Returns: Presentation outcome, including verifier redirect and raw
    ///   verifier response details when available.
    /// - Throws: ``WalletError`` when the request is invalid, credential
    ///   selection fails, signing fails, or verifier communication fails.
    public func present(
        request: URL,
        did: String? = nil,
        runPolicies: Bool? = nil
    ) async throws -> PresentationResult {
        try await bridge.present(request: request, did: did, runPolicies: runPolicies)
    }

    /// Resolves and previews an OpenID4VP presentation request without submitting credentials.
    ///
    /// - Parameter request: OpenID4VP authorization request URL received by the app.
    /// - Returns: A reviewable preview or a protocol error that can be returned after user interaction.
    /// - Throws: ``WalletError`` when the request cannot be resolved safely or a local wallet operation fails.
    public func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        try await bridge.previewPresentation(request: request)
    }

    /// Returns type metadata for selective options with requested claims. Use the prepared claim review to render consent.
    /// - Parameter request: The OpenID4VP authorization request URL.
    public func previewPresentationForClaimReview(request: URL) async throws -> PresentationPreviewResult {
        try await bridge.previewPresentationForClaimReview(request: request)
    }

    /// Prepares the effective claims for this selection without signing or sending credentials.
    /// Recompute after selection changes and submit the same selection snapshot that was displayed.
    /// - Parameters:
    ///   - previewHandle: Handle identifying the retained, wallet-bound presentation request.
    ///   - selectedCredentialOptions: Credentials selected for the requested queries.
    ///   - selectedDisclosureOptions: Selected optional disclosures, or nil for request-matched defaults.
    ///   - did: Optional holder DID to use consistently with the subsequent submission.
    /// - Returns: Effective credential claims and source/received path mappings for this selection.
    /// - Throws: A wallet error when the request, selection or credential format cannot be reviewed.
    public func reviewPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]? = nil,
        did: String? = nil
    ) async throws -> PreparedPresentationReview {
        try await bridge.reviewPresentation(previewHandle: previewHandle, selectedCredentialOptions: selectedCredentialOptions,
            selectedDisclosureOptions: selectedDisclosureOptions, did: did)
    }

    /// Resolves authenticated payment instructions for this selection without signing.
    /// Display the returned review before passing its revision to submission. Nil means no payment review is required.
    /// - Parameters:
    ///   - previewHandle: Handle returned by presentation preview.
    ///   - selectedCredentialOptions: Credentials selected for this presentation.
    ///   - selectedDisclosureOptions: Selected disclosures, or nil for the request-matched defaults.
    ///   - did: Optional holder DID, which must also be used for submission.
    /// - Returns: Validated payment instructions, or nil when the selection contains no SD-JWT payment.
    /// - Throws: A typed payment-consent error when review cannot be prepared safely.
    public func preparePaymentConsent(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]? = nil,
        did: String? = nil
    ) async throws -> PaymentConsent? {
        try await bridge.preparePaymentConsent(previewHandle: previewHandle, selectedCredentialOptions: selectedCredentialOptions,
            selectedDisclosureOptions: selectedDisclosureOptions, did: did)
    }

    /// Submits a presentation with user-selected credential options.
    ///
    /// - Parameters:
    ///   - reviewedStatus: Selected credential IDs mapped to the semantic revisions actually shown during consent.
    ///   - previewHandle: Handle returned by ``previewPresentation(request:)``.
    ///   - selectedCredentialOptions: Credential options selected from
    ///     ``previewPresentation(request:)``.
    ///   - selectedDisclosureOptions: Optional selectively disclosable claims
    ///     selected from ``previewPresentation(request:)``. Passing `nil`
    ///     preserves the wallet core's default request-matched disclosure set.
    ///   - did: Optional wallet DID to use for presentation.
    ///   - runPolicies: Optional policy execution override for presentation.
    ///   - paymentConsentRevision: Revision returned by payment preparation and explicitly reviewed by the user.
    /// - Returns: Presentation outcome.
    /// - Throws: ``WalletError`` when selection, signing, or verifier communication fails.
    /// Submits the selected credentials using the exact semantic status warnings rendered by the host.
    /// Throws `WalletError.credentialStatusReviewChanged` if those warnings change during authorization.
    public func submitStatusReviewedPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]? = nil,
        reviewedStatus: [String: String],
        did: String? = nil,
        runPolicies: Bool? = nil,
        paymentConsentRevision: String? = nil
    ) async throws -> PresentationResult {
        try await bridge.submitStatusReviewedPresentation(
            previewHandle: previewHandle,
            selectedCredentialOptions: selectedCredentialOptions,
            selectedDisclosureOptions: selectedDisclosureOptions,
            reviewedStatus: reviewedStatus,
            did: did,
            runPolicies: runPolicies,
            paymentConsentRevision: paymentConsentRevision
        )
    }

    /// Submits a presentation with user-selected credential options.
    ///
    /// - Parameters:
    ///   - previewHandle: Handle returned by ``previewPresentation(request:)``.
    ///   - selectedCredentialOptions: Credential options selected from
    ///     ``previewPresentation(request:)``.
    ///   - selectedDisclosureOptions: Optional selectively disclosable claims
    ///     selected from ``previewPresentation(request:)``. Passing `nil`
    ///     preserves the wallet core's default request-matched disclosure set.
    ///   - did: Optional wallet DID to use for presentation.
    ///   - runPolicies: Optional policy execution override for presentation.
    ///   - paymentConsentRevision: Revision returned by payment preparation and explicitly reviewed by the user.
    /// - Returns: Presentation outcome.
    /// - Throws: ``WalletError`` when selection, signing, or verifier communication fails.
    public func submitPresentation(
        previewHandle: PresentationPreviewHandle,
        selectedCredentialOptions: [PresentationCredentialSelection],
        selectedDisclosureOptions: [PresentationDisclosureSelection]? = nil,
        did: String? = nil,
        runPolicies: Bool? = nil,
        paymentConsentRevision: String? = nil
    ) async throws -> PresentationResult {
        try await bridge.submitPresentation(
            previewHandle: previewHandle,
            selectedCredentialOptions: selectedCredentialOptions,
            selectedDisclosureOptions: selectedDisclosureOptions,
            did: did,
            runPolicies: runPolicies,
            paymentConsentRevision: paymentConsentRevision
        )
    }

    /// Rejects a reviewed presentation request and consumes its preview handle.
    ///
    /// - Parameters:
    ///   - previewHandle: Handle returned by ``previewPresentation(request:)``.
    ///   - error: Optional authorization error code. Omit it to use the error detected during an invalid
    ///     preview, or `access_denied` for a valid request declined by the user.
    ///   - errorDescription: Optional verifier-facing error description.
    /// - Returns: Error-response delivery outcome.
    /// - Throws: ``WalletError`` when the handle is invalid or the error response cannot be sent.
    public func rejectPresentation(
        previewHandle: PresentationPreviewHandle,
        error: PresentationErrorCode? = nil,
        errorDescription: String? = nil
    ) async throws -> PresentationResult {
        try await bridge.rejectPresentation(
            previewHandle: previewHandle,
            error: error,
            errorDescription: errorDescription
        )
    }

    /// Discards a reviewed presentation after local dismissal.
    ///
    /// - Parameter previewHandle: Handle returned by ``previewPresentation(request:)``.
    /// - Throws: ``WalletError`` when the handle cannot be discarded.
    public func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        try await bridge.discardPresentationPreview(previewHandle)
    }

    /// Checks the selected proximity prerequisites without creating keys, UUIDs, or radio resources.
    /// - Parameter configuration: Capability dimensions and policy to evaluate.
    /// - Returns: A truthful capability report for every modeled dimension.
    public func proximityPresentationCapabilities(
        configuration: ProximityConfiguration = .init()
    ) async throws -> ProximityCapabilities {
        try await bridge.proximityPresentationCapabilities(configuration: configuration)
    }

    /// Starts one single-use in-person proximity presentation session.
    /// - Parameter configuration: Immutable configuration for this session.
    /// - Returns: A session whose state stream drives all host presentation and actions.
    public func startProximityPresentation(
        configuration: ProximityConfiguration = .init()
    ) async throws -> ProximitySession {
        ProximitySession(
            bridge: try await bridge.startProximityPresentation(configuration: configuration)
        )
    }
    /// Returns the current IdentityDocumentServices capability snapshot.
    public func digitalCredentialCapabilities() async -> DigitalCredentialCapabilities {
        #if canImport(WalletCore) && os(iOS)
        if #available(iOS 26.0, *),
           let appGroupIdentifier = configuration.crossProcessAccess?.appGroupIdentifier {
            let status = await IdentityDocumentProviderRegistrationStore().status
            DigitalCredentialRegistrationStorage.persist(
                status: status,
                appGroupIdentifier: appGroupIdentifier
            )
        }
        #endif
        return bridge.digitalCredentialCapabilities()
    }

    /// Retains Apple's parsed Annex C request until the user consents to raw request access.
    ///
    /// - Parameters:
    ///   - parsedRequest: Apple's pre-consent parsed document request.
    ///   - verifiedOrigin: Platform-verified origin bound to the request.
    ///   - selectedRegistryEntryIDs: Optional platform-selected credential metadata IDs.
    public func previewAnnexCPresentation(
        parsedRequest: AnnexCParsedRequest,
        verifiedOrigin: String,
        selectedRegistryEntryIDs: [String] = []
    ) async throws -> AnnexCPresentationPreview {
        try await bridge.previewAnnexCPresentation(
            parsedRequest: parsedRequest,
            verifiedOrigin: verifiedOrigin,
            selectedRegistryEntryIDs: selectedRegistryEntryIDs
        )
    }

    /// Verifies the raw request against the retained preview and returns the HPKE response JSON.
    ///
    /// - Parameters:
    ///   - reviewedStatus: Selected credential IDs mapped to the semantic revisions actually shown during consent.
    ///   - requestID: Handle returned by ``previewAnnexCPresentation(parsedRequest:verifiedOrigin:selectedRegistryEntryIDs:)``.
    ///   - verifiedOrigin: Platform-verified origin bound to the preview.
    ///   - deviceRequestBase64URL: Raw post-consent device request.
    ///   - encryptionInfoBase64URL: Raw post-consent encryption information.
    ///   - selectedCredentialOptions: User-approved credentials, one per requested document.
    /// Submits an Annex C response only while the selected cached status warnings remain as reviewed.
    public func submitStatusReviewedAnnexCPresentation(
        reviewedStatus: [String: String],
        requestID: String,
        verifiedOrigin: String,
        deviceRequestBase64URL: String,
        encryptionInfoBase64URL: String,
        selectedCredentialOptions: [PresentationCredentialSelection]
    ) async throws -> DigitalCredentialResponse {
        try await bridge.submitStatusReviewedAnnexCPresentation(
            reviewedStatus: reviewedStatus,
            requestID: requestID,
            verifiedOrigin: verifiedOrigin,
            deviceRequestBase64URL: deviceRequestBase64URL,
            encryptionInfoBase64URL: encryptionInfoBase64URL,
            selectedCredentialOptions: selectedCredentialOptions
        )
    }

    /// Verifies the raw request against the retained preview and returns the HPKE response JSON.
    ///
    /// - Parameters:
    ///   - requestID: Handle returned by ``previewAnnexCPresentation(parsedRequest:verifiedOrigin:selectedRegistryEntryIDs:)``.
    ///   - verifiedOrigin: Platform-verified origin bound to the preview.
    ///   - deviceRequestBase64URL: Raw post-consent device request.
    ///   - encryptionInfoBase64URL: Raw post-consent encryption information.
    ///   - selectedCredentialOptions: User-approved credentials, one per requested document.
    public func submitAnnexCPresentation(
        requestID: String,
        verifiedOrigin: String,
        deviceRequestBase64URL: String,
        encryptionInfoBase64URL: String,
        selectedCredentialOptions: [PresentationCredentialSelection]
    ) async throws -> DigitalCredentialResponse {
        try await bridge.submitAnnexCPresentation(
            requestID: requestID,
            verifiedOrigin: verifiedOrigin,
            deviceRequestBase64URL: deviceRequestBase64URL,
            encryptionInfoBase64URL: encryptionInfoBase64URL,
            selectedCredentialOptions: selectedCredentialOptions
        )
    }

}
