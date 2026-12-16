import Foundation
#if os(iOS)
import IdentityDocumentServices
#endif

/// Actor-isolated entry point for the walt.id wallet SDK on iOS.
///
/// Create one wallet actor per app-level wallet identity. Its methods can interleave at suspension points.
/// The host owns its UI tasks and consent state.
@available(macOS 10.15, *)
public actor Wallet {
    /// Configuration used to create this wallet.
    public let configuration: WalletConfiguration
    /// Opens the configured storage and initializes it on first use. Reopen with the same wallet ID, stores and database key.
    /// The caller owns the actor. Finish active operations before calling ``close()``.
    ///
    /// - Parameter configuration: Account, storage, signing policy, trust and platform integrations.
    ///   Supply these settings on each open. Copying a configuration retains its provider references.
    /// - Throws: ``WalletError/invalidInput(_:)`` for invalid configuration. Storage and key-provider
    ///   failures can also prevent opening. Caller cancellation propagates through the async bridge.
    public init(configuration: WalletConfiguration = .init()) async throws {
        try Task.checkCancellation()
        self.configuration = configuration
        self.bridge = try await DefaultWalletCoreBridgeFactory.makeBridge(configuration: configuration)
    }

    /// Signing identity creation and recovery. Options are issued and validated by the shared core.
    public var signingIdentity: SigningIdentityManager { SigningIdentityManager(core: bridge.signingIdentityCore) }

    /// Emits wallet issuance and presentation progress events.
    ///
    /// Events cover all operations on this wallet and have no operation ID. New observers
    /// receive no history. A slow observer can miss older events. Use call results for outcomes,
    /// re-read stored records after interruption and ask the verifier when delivery matters.
    /// Cancel the observing task when the screen or wallet closes.
    public var events: AsyncStream<WalletEvent> {
        bridge.events
    }

    /// Streams initial and updated local status, including expiry, without contacting issuers.
    /// A slow consumer can miss intermediate snapshots. Cancel the consuming task on lock. Close
    /// ends observation. After a read or decoding error, show unavailable status and subscribe again
    /// when access recovers. Signal external writes with ``invalidateCredentialStatusSnapshot()``.
    public var credentialStatuses: AsyncThrowingStream<CredentialStatusSnapshot, Error> { bridge.credentialStatuses }

    /// Evaluates local evidence, pending notices and the next useful refresh time without issuer requests.
    /// Can reconcile a previously displayed notice acknowledgement with storage.
    /// - Throws: A read or decoding error. Withhold any earlier clear indicator until a current assessment is available.
    public func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot { try await bridge.credentialStatusSnapshot() }

    /// Reads the saved foreground opt-in and current binding. Returns nil when the store or namespace
    /// cannot enroll. An eligible wallet without a binding can be off or paused.
    public func credentialStatusMaintenanceEnrollment() async throws -> CredentialStatusMaintenanceEnrollment? {
        try await bridge.credentialStatusMaintenanceEnrollment()
    }

    /// Commits a choice from an authorized foreground session. Reconcile app scheduling even after interruption.
    /// - Parameter preference: Pause or opt out to retire the grant. Re-enabling after retirement creates a new grant.
    /// - Returns: The saved choice, or nil if enrollment is unavailable. Schedule only a non-nil private binding.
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

    /// Signals active status streams to reread after external writes. Returns before the next update.
    /// Use ``credentialStatusSnapshot()`` for an immediate local read, including on unlock.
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

    /// Runs one due-only pass against an enrolled managed wallet. The app schedules the task, cancels
    /// on expiration and completes it once. Compare the delivered binding with the current one before
    /// retiring work or posting a generic alert. Reconcile on unlock even if no result reached the caller.
    /// See the [scheduling guide](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status#schedule-background-status-checks).
    /// - Parameters:
    ///   - binding: The opaque grant saved privately after enrollment.
    ///   - crossProcessAccess: The original App Group and Keychain access group, if configured.
    ///   - maxItems: Attempt limit from 1 through 1000. Fresh rows can be scanned without spending it.
    ///   - budget: Cooperative seconds, rounded down to a positive representable millisecond count.
    ///     Synchronous storage work, including open and close, can extend elapsed time.
    /// - Returns: Progress, a reason to retry later, or an ineligible binding. Cancellation can follow a durable write.
    /// - Throws: ``WalletError/invalidInput(_:)`` for invalid limits. Propagate cancellation to the task owner.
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


    /// Checks stored references with the built-in mobile resolver. A pass allows 100 attempts and a
    /// cooperative 30-second budget. Scanning and storage can take longer. See the
    /// [refresh and recovery guide](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status).
    /// - Parameters:
    ///   - ids: Omit for all rows. Duplicate IDs collapse. Every explicit ID must exist at selection.
    ///   - force: Request network revalidation for eligible work. An active check can be shared and
    ///     server limits still apply. By default fresh records can be skipped.
    /// - Returns: Results in work order. Match by reference. Completed attempts can contain errors.
    ///   Retry deferred work later, reload removed rows and render ``credentialStatusSnapshot()``.
    /// - Throws: ``WalletError/invalidInput(_:)`` for an empty selection, blank ID or missing row before
    ///   network work. A later error or cancellation can follow individual commits. Reread local status.
    public func refreshCredentialStatuses(ids: [String]? = nil, force: Bool = false) async throws -> [CredentialStatusRefreshResult] {
        try await bridge.refreshCredentialStatuses(ids: ids, force: force)
    }

    /// Stops wallet work and releases owned resources. Durable stores keep committed credentials and
    /// checkpointed issuance. Check ``listDeferredIssuance()`` first. If a delivery exists only in
    /// memory or you cannot confirm persistence, keep this handle open to recover it.
    /// Closing invalidates pending previews and reviews. Preview again after reopening.
    /// Finish or cancel and await active wallet operations before closing. If the calling task
    /// is already cancelled, close from a fresh task and await its result.
    ///
    /// Once admitted, close ends event and status observation and runs cleanup even if the caller
    /// cancels. Ordinary operations then throw ``WalletError/walletClosed``. Repeating a successful close is safe.
    ///
    /// - Throws: ``WalletError/storageInUse(_:)`` if an operation is still active. The wallet remains
    ///   open in that case. If cleanup fails after admission, ordinary operations remain closed.
    ///   Retain the same handle and retry close before switching wallets.
    public func close() async throws { try await bridge.close() }

    /// Checks an additional key against platform defaults. A check can probe native support. Success
    /// cannot predict approval. Use the signing identity manager's creation options for its separate
    /// authorization, hardware, attestation and recovery requirements.
    ///
    /// - Parameters:
    ///   - keyType: Algorithm to check; defaults to the identity algorithm, P-256.
    ///   - policy: Use the wallet default or supply an explicit policy. For unprotected use, pass .explicit(.none).
    public func keyUseAuthorizationPreflight(
        keyType: WalletKeyType = .secp256r1,
        policy: WalletKeyAuthorizationChoice = .walletDefault
    ) async throws -> WalletKeyUseAuthorizationPreflight {
        try await bridge.keyUseAuthorizationPreflight(
            keyType: keyType,
            policy: policy.resolved(default: configuration.keyAuthorization.policy)
        )
    }

    /// Creates additional holder keys. Initialize or restore the signing identity first.
    /// These keys remain in the wallet even if the holder later declines an offer. Choose fresh
    /// keys during acceptance when the app does not need their bindings ahead of time.
    ///
    /// - Parameters:
    ///   - count: Number of holder keys to create.
    ///   - keyType: Cryptographic key type supported by the issuer.
    ///   - didMethod: Optional DID method for each key. Omit for key-only holders.
    ///   - policy: Uses the wallet default unless explicitly overridden. Pass .explicit(.none) for unprotected use.
    /// - Returns: Bindings suitable for explicit credential selections.
    /// - Throws: ``WalletError`` if creation fails; the core cleans up a partially created batch.
    public func createIssuanceHolderKeys(
        count: Int,
        keyType: WalletKeyType = .secp256r1,
        didMethod: String? = nil,
        policy: WalletKeyAuthorizationChoice = .walletDefault
    ) async throws -> [IssuanceHolderBinding] {
        try await bridge.createIssuanceHolderKeys(count: count, keyType: keyType, didMethod: didMethod,
            policy: policy.resolved(default: configuration.keyAuthorization.policy))
    }

    /// Starts a typed pre-authorized or authorization-code issuance session.
    ///
    /// - Parameter request: Credential offer and optional holder-binding configuration.
    /// - Returns: A retained offer and its selected grant. Before confirmation, discovery can contact
    ///   the offer host, credential issuer and candidate authorization servers. HTTPS is required by default.
    ///   Discovery prefers a usable browser grant and tries browser authorization when grants are
    ///   omitted. Starting does not redeem a grant. Reviews expire after ten minutes and may be
    ///   evicted earlier if new offers exceed the limit of 32 idle sessions.
    /// - Throws: `CancellationError` if the task is interrupted during discovery. A failed fetch
    ///   or decode leaves no offer to decline. Other failures, including invalid input, unavailable
    ///   keys and storage errors, throw ``WalletError``. Select a localized message by case and
    ///   keep the offer and diagnostic text private. See <doc:ObservingEventsAndErrors>.
    public func startIssuance(_ request: IssuanceRequest) async throws -> IssuanceSession {
        guard !request.offer.absoluteString.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw WalletError.invalidInput("Credential offer URI must not be blank")
        }
        return try await IssuanceSession(bridge.startIssuance(request: request), wallet: self)
    }

    /// Reopens an offer in the same wallet, returning nil when the offer is no longer available.
    /// Retry a failed storage read when the store is available. If this throws
    /// ``WalletError/issuanceOutcomeUncertain``, check the original issuance and saved
    /// credentials before starting another exchange.
    /// - Parameter id: Session reference saved while reviewing the offer.
    public func resumeIssuance(_ id: IssuanceSessionID) async throws -> IssuanceSession? {
        try await bridge.resumeIssuance(id: id).map { try IssuanceSession($0, wallet: self) }
    }

    /// Check whether the holder can edit or repeat the reviewed choices.
    /// - Parameter sessionID: Identifier of the original offer.
    /// - Returns: The current state of the local review.
    public func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState {
        try await bridge.issuanceReviewState(sessionID: sessionID)
    }

    /// Delivers the original browser callback to the wallet identified by the single decoded state.
    /// Keep the private mapping after an invalid callback. A matching `access_denied` consumes it
    /// and returns cancellation. Check prior progress after an interrupted exchange before trying again.
    /// See [browser return routing](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#configure-browser-returns).
    /// - Parameters:
    ///   - id: Browser continuation saved before leaving the wallet.
    ///   - callback: Exact URI returned to the application.
    public func completeAuthorization(_ id: IssuanceAuthorizationID, callback: URL) async throws -> IssuanceOutcome {
        try await bridge.completeAuthorization(id.rawValue, callback: callback)
    }

    /// Restores the issuer, remaining targets and copy counts for fresh approval, or nil if signing is no longer pending.
    /// - Parameter id: Original issuance session ID saved during offer review.
    public func pendingIssuanceSigning(_ id: IssuanceSessionID) async throws -> IssuanceSigningReview? {
        try await bridge.pendingIssuanceSigning(id: id)
    }

    /// Retries the remaining proofs after fresh holder approval, using the original selection and keys.
    /// - Parameter sessionID: Original issuance session awaiting signing approval.
    public func retryIssuanceSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try await bridge.retryIssuanceSigning(sessionID: sessionID.rawValue)
    }

    /// Declines the remaining proofs and preserves earlier deliveries. Check the outcome before dismissing the review.
    /// - Parameter sessionID: Original issuance session whose remaining requests the holder declined.
    public func declineIssuanceSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try await bridge.declineIssuanceSigning(sessionID: sessionID.rawValue)
    }

    /// Cancels an offer awaiting acceptance or browser return. Pending deliveries and signing
    /// decisions survive a stale cancellation. Check the outcome before clearing the saved handle.
    /// - Parameter sessionID: Reference for the offer to cancel.
    /// - Returns: A cancellation outcome on success. Inspect any failure before dismissing the review.
    /// - Throws: Task interruption can throw `CancellationError` independently of the outcome.
    public func cancelIssuance(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try await bridge.cancelIssuance(sessionID: sessionID.rawValue)
    }

    /// Permanently abandons one pending delivery in this wallet. Confirm with the holder first.
    ///
    /// This can erase the only copy of a credential awaiting local storage. Already stored credentials
    /// stay in the wallet. The wallet sends no message to the issuer.
    ///
    /// - Parameter id: Wallet-local delivery from ``listDeferredIssuance()``. An absent ID has no effect.
    /// - Throws: ``WalletError`` if the delivery is busy, uncertain, changes or cannot be removed.
    public func discardDeferredIssuance(_ id: DeferredIssuanceID) async throws {
        try await bridge.discardDeferredIssuance(deferredCredentialID: id.rawValue)
    }

    /// Reads the last grant result and the last result of each separately resumed delivery after interruption.
    ///
    /// The encrypted wallet keeps each result for 24 hours after its last update. Reading never contacts
    /// the issuer or retries a save. Compare pending IDs with ``listDeferredIssuance()`` before offering to resume.
    ///
    /// - Parameter sessionID: Original offer ID saved by the app.
    /// - Returns: Historical observations, or an empty array if none are available. Missing evidence cannot
    ///   establish that a request is safe to repeat.
    /// - Throws: ``WalletError`` if the wallet is closed or the records cannot be read.
    public func recentIssuanceResults(sessionID: IssuanceSessionID) async throws -> [IssuanceReceipt] {
        try await bridge.recentIssuanceResults(sessionID: sessionID)
    }

    /// Lists retained deferred operations after an interrupted flow or wallet recreation.
    /// Neither reopening nor listing polls the issuer. Your app schedules collection using the
    /// wallet-local delivery ID and the latest `intervalSeconds`.
    ///
    /// - Returns: Current owners and progress. Keep the wallet open when a delivery's latest state
    ///   exists only in memory. Refresh after each attempted resume.
    /// - Throws: ``WalletError`` if the protected continuation store cannot be read.
    public func listDeferredIssuance() async throws -> [DeferredCredential] {
        try await bridge.listDeferredIssuance()
    }

    /// Resumes an issuer poll or pending local save without exposing its access material.
    /// An early poll returns the remaining wait without contacting the issuer. Supplying receipt
    /// authorities makes verification required for later attempts, even on an early poll. A local
    /// save skips collection and can notify the issuer only without interactive signing.
    /// After a migration save, the wallet can request the remaining datasets under the original approval.
    /// See [delivery recovery](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#resume-deferred-issuance).
    ///
    /// - Parameter id: Deferred reference from an issuance outcome or the retained listing.
    /// - Returns: A stored, still-deferred, or failed outcome.
    /// - Throws: ``WalletError`` when the SDK bridge cannot perform the transition.
    public func resumeDeferredIssuance(_ id: DeferredIssuanceID) async throws -> IssuanceOutcome {
        try await bridge.resumeDeferredIssuance(deferredCredentialID: id.rawValue)
    }

    /// Loads every full credential. Use ``credentialSummaries()`` for card lists.
    ///
    /// - Returns: Stored credentials with local status when available.
    /// - Throws: ``WalletError`` when local storage cannot be read.
    public func credentials() async throws -> [Credential] {
        try await bridge.credentials()
    }

    /// Lists wallet-local rows in store order. Use ``CredentialSummary/display(preferredLocales:)`` offline.
    /// The managed store reads display fields without loading signed payloads.
    /// Custom stores can enumerate full records.
    /// - Throws: A storage or decoding error can fail the whole list. Preserve the store and restore access.
    ///   Use ``credential(id:)`` for a known row.
    public func credentialSummaries() async throws -> [CredentialSummary] {
        try await bridge.credentialSummaries()
    }

    /// Reads one full credential and available local status without contacting issuers.
    /// - Parameter id: The stored credential identifier in this wallet.
    /// - Returns: Nil for a missing row. Reload the list in that case. A readable detail can have nil
    ///   status if the advisory cannot be decoded. Treat it as unavailable.
    /// - Throws: A storage or credential decoding error.
    public func credential(id: String) async throws -> Credential? {
        try await bridge.credential(id: id)
    }

    /// Removes a local record and its managed status. Its signing identity and issuer credential survive.
    /// Picker registration is separate and can run even after a miss.
    /// - Parameter id: The identifier in the current wallet. Coordinate concurrent custom-store replacements.
    /// - Returns: True if a record was removed, false if absent.
    /// - Throws: A failure or cancellation can follow removal. Reread the ID in this wallet and confirm
    ///   any replacement before retrying. When enabled, rebuild registration independently and reconcile
    ///   Identity Document Services. See [recovery](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#manage-stored-credentials).
    public func deleteCredential(id: String) async throws -> Bool {
        try await bridge.deleteCredential(id: id)
    }

    /// Deletes wallet-local state and managed persistence material.
    ///
    /// When registration is enabled, erasure attempts to withdraw the saved entries. For confirmed
    /// removal, call ``withdrawDigitalCredentialRegistration()`` first, check its result and reconcile
    /// the empty list with Identity Document Services.
    /// Cancellation before admission stops deletion. Once erasure starts, cleanup can continue after
    /// cancellation. Ordinary operations throw ``WalletError/walletClosed``. Retry deletion on this actor.
    /// It can reopen data at the original location. Retire old handles before reusing that location.
    /// A successful erase is idempotent. Stop maintenance and coordinate shared storage with extensions.
    /// Track pending deletion outside the wallet. After process exit reopen with the original stores
    /// and resume teardown before normal use. Remote backup copies need separate cleanup.
    /// See [Close or Erase a Wallet](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#close-or-erase-a-wallet).
    /// - Throws: ``WalletError`` when local wallet material cannot be deleted.
    ///   A busy wallet throws ``WalletError/storageInUse(_:)`` before deletion begins. Close overlapping handles or finish active work and retry.
    public func deleteLocalData() async throws {
        try Task.checkCancellation()
        try await bridge.deleteLocalData()
    }

    /// Resolves and previews an OpenID4VP presentation request without submitting credentials.
    ///
    /// Before returning, this can fetch a Request Object, resolve verifier identity and contact SD-JWT
    /// type metadata hosts for stored candidates, even for an inline request. Check the
    /// [verifier trust guide](https://docs.walt.id/community-stack/mobile-wallet/security#authenticate-a-remote-verifier)
    /// before enabling preview.
    ///
    /// Both results include the response destination and message protection. Show them before
    /// asking the holder to share or send an error. Dismissing the preview sends nothing.
    ///
    /// - Parameter request: OpenID4VP authorization request URL received by the app.
    /// - Returns: A reviewable preview or a protocol error that can be returned after user interaction.
    /// - Throws: ``WalletError`` when the request cannot be resolved safely or a local wallet operation fails.
    public func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        try await bridge.previewPresentation(request: request)
    }

    /// Prepares the effective claims for this selection without signing or sending credentials.
    /// Starting a new review for this preview supersedes its previous review. Show the destination,
    /// response protection, credential claims, status advisories and each transaction with its authorizing card before asking
    /// the holder to confirm. Include the verifier's stated ``PresentationClaimLocation/intentToRetain``
    /// once per mdoc element when supplied.
    /// If ``ReviewedPresentationClaims/idTokenSubject`` is present, also show the identifier and
    /// signing key information and explain that reuse can link presentations. Resolving a DID
    /// during review can contact its resolver.
    /// - Parameters:
    ///   - previewHandle: Handle identifying the retained, wallet-bound presentation request.
    ///   - selection: The credentials and disclosures captured for this review.
    ///   - did: Optional holder DID to use consistently with the subsequent submission.
    /// - Returns: The wallet-owned review to pass to ``submitPresentation(_:)`` after approval.
    /// - Throws: A wallet error when the request, selection or credential format cannot be reviewed.
    public func reviewPresentation(
        previewHandle: PresentationPreviewHandle,
        selection: PresentationSelection,
        did: String? = nil
    ) async throws -> PresentationReview {
        try await bridge.retainPresentation(previewHandle: previewHandle, selection: selection, did: did, owner: self)
    }

    /// Submits the confirmed disclosure, including any reviewed Self-Issued ID Token.
    /// Each built-in payment requires fresh biometric approval with the selected credential’s
    /// protected key. Cancellation or unavailable protection prevents delivery.
    /// - Parameter review: Latest review issued by this actor that the holder just confirmed.
    /// - Returns: A prepared response for host delivery or the result of transmission. Success consumes the preview.
    /// - Throws: ``WalletError/invalidInput(_:)`` for a review from another actor. If the identity,
    ///   credential disclosures or status advisories changed, obtain a fresh review and ask again.
    public func submitPresentation(_ review: PresentationReview) async throws -> PresentationResult {
        guard review.owner === self else { throw WalletError.invalidInput("Review belongs to another wallet") }
        return try await review.submit()
    }

    /// Rejects a reviewed presentation request and consumes its preview handle.
    ///
    /// Show the preview's destination before asking permission to notify the verifier. The error
    /// can include the request's state, which lets the verifier associate it with this interaction.
    /// For `direct_post.jwt`, the wallet encrypts the error or fails locally. To close without
    /// replying, use ``discardPresentationPreview(_:)``. Deliver prepared denials as follows.
    ///
    /// ```swift
    /// let result = try await wallet.rejectPresentation(
    ///     previewHandle: previewHandle
    /// )
    ///
    /// switch result {
    /// case .acknowledged(_, let redirectURL):
    ///     if let redirectURL { await openAllowedContinuation(redirectURL) }
    ///     showRejectionComplete()
    /// case .openURL(let url, let deadline):
    ///     await deliverAllowedURL(url, before: deadline)
    /// case .submitForm(let html, let deadline):
    ///     await submitIsolatedForm(html, before: deadline)
    /// case .httpError, .unconfirmed:
    ///     checkWithVerifierBeforeTryingAgain()
    /// }
    /// ```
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
    /// - Returns: The observed availability of each requested capability and any reported limitations.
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

    /// Rebuilds registration from stored credentials under this wallet's current receipt trust policy.
    /// Requires an open wallet configured with ``WalletConfiguration/registersDigitalCredentials`` and shared access.
    /// Each call writes a new desired list. Keep the returned result if the UI needs to show the last attempt.
    /// Call after a trust-key rollover or a failed registration. Reconcile a saved projection with Identity Document Services.
    /// See the [provider guide](https://docs.walt.id/community-stack/mobile-wallet/digital-credentials-api#apply-the-saved-list-to-apple).
    /// - Returns: The provider's replacement or projection result.
    public func refreshDigitalCredentialRegistration() async throws -> CredentialRegistrationResult {
        try await bridge.refreshDigitalCredentialRegistration()
    }

    /// Stops registration on this handle and requests removal of this wallet's picker entries.
    ///
    /// Keep registration off when reopening. Stop other publishers first. Use the original App Group
    /// even when registration is already disabled. Credentials stay in the wallet.
    /// - Returns: An empty saved projection for the host to reconcile with Identity Document Services,
    ///   or an unavailable reason. Retry a failed withdrawal. Saving alone cannot confirm OS removal.
    public func withdrawDigitalCredentialRegistration() async throws -> CredentialRegistrationResult {
        try await bridge.withdrawDigitalCredentialRegistration()
    }

    /// Reports the adapter's last observation. On iOS 26 or later with registration and an App Group
    /// enabled, this reads Apple's authorization and saves the status for future capability checks.
    /// It neither publishes entries nor confirms entitlement, extension wiring or reader policy.
    public func digitalCredentialCapabilities() async -> DigitalCredentialCapabilities {
        #if canImport(WalletCore) && os(iOS)
        if #available(iOS 26.0, *), configuration.registersDigitalCredentials,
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

    /// Requires an explicit Annex C reader policy. Use the Apple request initializer and show
    /// the verified origin, document requirements, values and retention intent. Explain which
    /// readers the policy permits while authentication is pending. Submit on the same wallet.
    ///
    /// - Parameters:
    ///   - parsedRequest: Apple's pre-consent parsed document request.
    ///   - verifiedOrigin: Platform-verified origin bound to the request.
    ///   - selectedRegistryEntryIDs: Nonempty IDs restrict the review to eligible entries. Stale IDs fail.
    ///     Empty searches the whole wallet, including unregistered cards. For a restricted provider,
    ///     load the active projection, stop on an empty scope and recheck it before returning data.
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
    /// Cancels a retained Annex C review, including pending submission. Dismiss Apple's request
    /// separately. Discard cannot undo a signature or recall bytes already handed to the platform.
    /// - Parameter requestID: The preview's request ID on this wallet.
    public func discardAnnexCPreview(requestID: String) async throws {
        try await bridge.discardAnnexCPreview(requestID: requestID)
    }

    /// Verifies the raw request and prepares an encrypted response while the reviewed status remains current.
    /// Status can change after signing starts. On a status mismatch, discard the preview and
    /// ask for consent on a new preview. The delivery rules of ``submitAnnexCPresentation(_:)`` apply.
    ///
    /// - Parameters:
    ///   - submission: Holder-approved selections and the platform request bound to the preview.
    ///   - reviewedStatus: Selected credential IDs mapped to the semantic revisions shown during consent.
    public func submitStatusReviewedAnnexCPresentation(_ submission: AnnexCSubmission, reviewedStatus: [String: String]) async throws -> DigitalCredentialResponse {
        try await bridge.submitStatusReviewedAnnexCPresentation(submission, reviewedStatus: reviewedStatus)
    }

    /// Checks the raw request, reported signers and selected credentials against the retained
    /// preview, applies the reader policy and returns the HPKE response JSON. Obtain fresh consent
    /// if any reviewed fact changes or signing has started. Success consumes the preview.
    /// Return the decoded sealed bytes to Apple. If handoff fails after releasing those bytes,
    /// delivery is uncertain. Check with the requester before starting another request.
    ///
    /// - Parameters:
    ///   - submission: Holder-approved selections and the platform request bound to the preview.
    public func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse {
        try await bridge.submitAnnexCPresentation(submission)
    }

    init(
        configuration: WalletConfiguration = .init(),
        bridge: any WalletCoreBridge
    ) {
        self.configuration = configuration
        self.bridge = bridge
    }

    let bridge: any WalletCoreBridge

}

extension Wallet {
    /// Accepts a browser grant and builds its request using the app's registered client and exact redirect.
    /// - Parameters:
    ///   - session: Browser grant returned by the wallet.
    ///   - registration: Client identifier and exact registered callback URI.
    ///   - credentials: Selected configurations and copy counts. Omit to use the offered defaults.
    func beginAuthorization(
        _ session: IssuanceSessionID,
        registration: IssuanceClientRegistration,
        credentials: [IssuanceCredentialSelection]? = nil
    ) async throws -> PendingIssuanceAuthorization {
        let redirect = registration.redirectURI.absoluteString
        guard !registration.clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !redirect.isEmpty, redirect == redirect.trimmingCharacters(in: .whitespacesAndNewlines) else {
            throw WalletError.invalidInput("A registered client ID and callback URI are required")
        }
        let request = try await bridge.beginAuthorizationIssuance(
            sessionID: session.rawValue, registration: registration, credentials: credentials
        )
        return PendingIssuanceAuthorization(id: .init(session: session), request: request, wallet: self)
    }

    /// Accepts the pre-authorized grant. Supply a client identity when the authorization server requires one.
    /// - Parameters:
    ///   - session: Pre-authorized grant returned by the wallet.
    ///   - transactionCode: Code entered by the holder when the offer requires one.
    ///   - credentials: Selected configurations and copy counts.
    ///   - clientID: Client identifier when required by the authorization server.
    func accept(
        _ session: IssuanceSessionID,
        transactionCode: String? = nil,
        credentials: [IssuanceCredentialSelection]? = nil,
        clientID: String? = nil
    ) async throws -> IssuanceOutcome {
        try await bridge.continuePreAuthorizedIssuance(
            sessionID: session.rawValue, clientID: clientID, transactionCode: transactionCode, credentials: credentials
        )
    }
}
