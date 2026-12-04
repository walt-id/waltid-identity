import Foundation

/// Stable category for a sanitized issuance failure.
public enum IssuanceErrorCode: Equatable, Sendable {
    /// The session identifier is unknown, expired, or already consumed.
    case invalidSession

    /// The authorization callback failed session or redirect validation.
    case invalidCallback

    /// Required application input is missing or invalid.
    case invalidInput

    /// The authorization server returned an OAuth authorization error.
    case authorizationFailed

    /// Issuer or authorization server metadata is invalid or unsupported.
    case issuerMetadata

    /// The issuer failed the configured certificate or registry checks.
    case issuerNotTrusted

    /// The configured trust source could not provide a decision.
    case issuerTrustUnavailable

    /// The issuer or authorization server rejected a protocol request.
    case issuerResponse
    /// The issued credential did not match a configured receipt authority.
    case issuerTrust

    /// A transport failure prevented issuer communication.
    case network

    /// A remote request is running or its response was lost; automatic retry is unsafe.
    case remoteOutcomeUncertain

    /// A local save is running or stopped without releasing ownership; automatic takeover is unsafe.
    case storageOutcomeUncertain

    /// Key selection, signing, or proof generation failed.
    case crypto

    /// Credential parsing or local persistence failed.
    case storage

    /// A protocol response was structurally invalid or inconsistent.
    case `protocol`
}

/// The next action the wallet can still accept for this issuance.
public enum IssuanceRetry: Equatable, Sendable {
    /// Correct the input and accept the reviewed offer again.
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
    public init(code: IssuanceErrorCode, message: String, targetFailure: IssuanceTargetFailure? = nil, retry: IssuanceRetry? = nil) {
        self.code = code
        self.message = message
        self.targetFailure = targetFailure
        self.retry = retry
    }
}

/// Immediate, deferred, cancelled, or failed result of one issuance transition.
///
/// Inspect every target, including progress returned with a failure.
///
/// ```swift
/// switch result {
/// case let .stored(_, ids):
///     showStoredCredentials(ids)
/// case let .deferred(_, storedIDs, pending):
///     showStoredCredentials(storedIDs)
///     showDeferredCredentials(pending)
/// case let .failed(_, failure, storedIDs, pending):
///     showStoredCredentials(storedIDs)
///     showDeferredCredentials(pending)
///     showIssuanceError(failure)
/// case .cancelled:
///     dismissIssuance()
/// }
/// ```
public enum IssuanceOutcome: Equatable, Sendable {
    /// All returned credentials were stored successfully.
    case stored(sessionID: String, credentialIDs: [String])

    /// At least one credential is awaiting issuer processing.
    case deferred(sessionID: String, storedCredentialIDs: [String], credentials: [DeferredCredential])

    /// The user or authorization server cancelled the issuance session.
    case cancelled(sessionID: String)

    /// The transition failed with a sanitized error and any credentials stored before the failure.
    case failed(sessionID: String, error: IssuanceFailure, storedCredentialIDs: [String], deferredCredentials: [DeferredCredential])
}
