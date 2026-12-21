import Foundation

/// Last recorded grant or delivery result. Use it to reconcile interrupted work after reopening the wallet.
public struct IssuanceReceipt: Equatable, Sendable, CustomStringConvertible {
    /// Last step reached by this operation.
    public enum Stage: Sendable {
        /// Redeeming a grant. A missing reply can still consume a single-use code.
        case token
        /// Preparing a proof or requesting a credential.
        case credential
        /// Collecting an earlier delivery from the issuer.
        case collection
        /// Saving credentials into this wallet.
        case storage
    }

    /// What the wallet can establish about the last step.
    public enum Status: Sendable {
        /// Work may still be running or its effect is unknown. Check with the issuer before another exchange.
        case unconfirmed
        /// The step failed. Check current session or delivery state for retry options.
        case failed
        /// A decision or delivery remained outstanding. Check the current list before resuming.
        case pending
        /// The wallet confirmed storage. The holder may since have removed the cards.
        case stored
    }

    /// ID of a separately resumed delivery. Nil for the grant and its immediate deliveries.
    public let deliveryID: DeferredIssuanceID?
    /// Last step recorded by the wallet.
    public let stage: Stage
    /// Last observed outcome of this operation.
    public let status: Status
    /// IDs confirmed stored, including earlier successes in a partial batch.
    public let storedCredentialIDs: [String]
    /// Local deliveries outstanding at that step. They may since have completed.
    public let pendingDeliveryIDs: [DeferredIssuanceID]

    /// Diagnostic description that omits all identifiers.
    public var description: String { "IssuanceReceipt(stage: \(stage), status: \(status))" }
}

/// Stable category for a sanitized issuance failure.
public enum IssuanceErrorCode: Equatable, Sendable {
    /// The session identifier is unknown, expired, or already consumed.
    case invalidSession

    /// Discard this unrelated reply. The original browser authorization remains available until expiry.
    case invalidCallback

    /// Required application input is missing or invalid.
    case invalidInput

    /// Issuance authorization was refused by the authorization server or the wallet provider.
    case authorizationFailed

    /// Issuer or authorization server metadata is invalid or unsupported.
    case issuerMetadata

    /// The credential failed a configured issuer check, such as a pinned key or registry policy.
    case issuerNotTrusted

    /// The configured trust source could not provide a decision.
    case issuerTrustUnavailable

    /// The issuer or authorization server rejected a protocol request.
    case issuerResponse

    /// A transport failed. Check retained work and recent results before starting another exchange.
    case network

    /// The issuer may have processed the request. Reconcile before another exchange.
    case remoteOutcomeUncertain

    /// A local save is running or stopped without releasing ownership; automatic takeover is unsafe.
    case storageOutcomeUncertain

    /// Key selection, signing, or proof generation failed.
    case crypto

    /// Credential parsing or local persistence failed.
    case storage

    /// A protocol response was structurally invalid or inconsistent.
    case `protocol`

    /// The wallet provider refused attestation because the registered wallet unit was revoked.
    case walletUnitRevoked
}

/// The next action the wallet can still accept for this issuance.
public enum IssuanceRetry: Equatable, Sendable {
    /// Reopen the offer and reuse any accepted choices. After a dismissed token proof,
    /// start a fresh browser authorization for the authorization-code grant. Never replay the old return.
    /// A retry can still fail. For example, `invalid_grant` can mean the grant expired.
    case offer
    /// Ask the holder before retrying the remaining proofs on the same session.
    case signing
}

/// The original offer and the exact requests still awaiting signing approval.
public struct IssuanceSigningReview: Equatable, Sendable {
    /// Original issuer and credential metadata for display.
    public let offer: IssuanceOfferPreview
    /// Only these targets remain, in request order.
    public let remaining: [PendingIssuanceTarget]
}

/// One remaining credential request and the number of holder bindings accepted for it.
public struct PendingIssuanceTarget: Equatable, Sendable {
    /// The granted credential request.
    public let target: IssuanceCredentialTarget
    /// Number of copies selected for this target.
    public let copies: Int
}

/// Sanitized error returned by a typed issuance transition.
public struct IssuanceFailure: Equatable, Sendable {
    /// Stable error category suitable for application control flow.
    public let code: IssuanceErrorCode

    /// A specific correction for an invalid holder choice, if applicable.
    public let bindingFailure: IssuanceBindingFailure?

    /// Public error description that excludes protocol secrets.
    public let message: String

    /// Failed target and unattempted targets, when failure occurred during credential processing.
    public let targetFailure: IssuanceTargetFailure?

    /// Available retry, or nil when neither action can be retried.
    public let retry: IssuanceRetry?

    /// Creates a failure with the session's retry decision.
    ///
    /// - Parameters:
    ///   - code: The category of the failed issuance transition.
    ///   - message: A public description that excludes protocol secrets.
    ///   - targetFailure: The failed credential target and any unattempted targets, when available.
    ///   - retry: The action still available on this session, if any.
    public init(code: IssuanceErrorCode, message: String, targetFailure: IssuanceTargetFailure? = nil,
                retry: IssuanceRetry? = nil) {
        self.code = code
        self.bindingFailure = nil
        self.message = message
        self.targetFailure = targetFailure
        self.retry = retry
    }

    init(bindingFailure: IssuanceBindingFailure, message: String, canRetryOffer: Bool) {
        self.code = .invalidInput
        self.bindingFailure = bindingFailure
        self.message = message
        self.targetFailure = nil
        self.retry = canRetryOffer ? .offer : nil
    }
}

/// One card confirmed saved during issuance.
public struct IssuedCredential: Equatable, Sendable, CustomStringConvertible {
    /// Wallet inventory ID. Match cards by this value even when a batch arrives out of order.
    public let id: String

    /// Requested configuration and granted dataset, when known. Protect this association if you need it
    /// after handling the result. The wallet's 24-hour history retains only local IDs and progress.
    public let target: IssuanceCredentialTarget?

    /// Describes a saved card and its known request, for example in a test wallet.
    ///
    /// - Parameters:
    ///   - id: Wallet-local identifier of the stored credential.
    ///   - target: The original selection, or nil if the association is unavailable.
    public init(id: String, target: IssuanceCredentialTarget? = nil) {
        self.id = id
        self.target = target
    }

    /// Omits wallet and dataset identifiers.
    public var description: String { "IssuedCredential(<redacted>)" }
}

/// Immediate, deferred, cancelled, or failed result of one issuance transition.
/// See [receiving credentials](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials).
///
/// Inspect every target, including progress returned with a failure.
///
/// ```swift
/// switch result {
/// case let .stored(_, stored):
///     showStoredCredentials(stored)
/// case let .deferred(_, stored, pending):
///     showStoredCredentials(stored)
///     showDeferredCredentials(pending)
/// case let .failed(_, failure, stored, pending):
///     showStoredCredentials(stored)
///     showDeferredCredentials(pending)
///     showIssuanceError(failure)
/// case .cancelled:
///     dismissIssuance()
/// }
/// ```
///
/// See [Record Partial Results](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#record-partial-results) for handling stored and pending items together.
public enum IssuanceOutcome: Equatable, Sendable {
    /// All returned credentials were stored successfully.
    case stored(sessionID: IssuanceSessionID, stored: [IssuedCredential])

    /// At least one credential is awaiting issuer processing.
    case deferred(sessionID: IssuanceSessionID, stored: [IssuedCredential], credentials: [DeferredCredential])

    /// The user or authorization server cancelled the issuance session.
    case cancelled(sessionID: IssuanceSessionID)

    /// The transition failed with a sanitized error and any credentials stored before the failure.
    /// The offer ID is absent when a failed delivery lookup could not establish its owner.
    case failed(sessionID: IssuanceSessionID?, error: IssuanceFailure, stored: [IssuedCredential], deferredCredentials: [DeferredCredential])
}
