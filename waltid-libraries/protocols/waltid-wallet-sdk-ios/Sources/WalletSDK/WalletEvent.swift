/// Progress for an issuance or presentation operation anywhere in this wallet.
///
/// Use the raw string value for the stable event name shared with Kotlin. Events can be
/// missed and carry no session ID. Read the operation result to decide what to show or retry.
public enum WalletEvent: String, CaseIterable, Sendable {
    /// Credential offer resolution completed.
    case issuanceOfferResolved = "issuance_offer_resolved"
    /// Wallet attestation was obtained.
    case issuanceAttestationObtained = "issuance_attestation_obtained"
    /// Issuance token was obtained.
    case issuanceTokenObtained = "issuance_token_obtained"
    /// Credential proof was signed.
    case issuanceProofSigned = "issuance_proof_signed"
    /// Credential was received from the issuer.
    case issuanceCredentialReceived = "issuance_credential_received"
    /// Issuance was deferred by the issuer.
    case issuanceDeferred = "issuance_deferred"
    /// Credential was stored locally.
    case issuanceCredentialStored = "issuance_credential_stored"
    /// An issuance step finished. Inspect the result for stored IDs and any outstanding work.
    case issuanceCompleted = "issuance_completed"
    /// Issuance failed.
    case issuanceFailed = "issuance_failed"
    /// Presentation request was parsed.
    case presentationRequestParsed = "presentation_request_parsed"
    /// Presentation credentials were selected.
    case presentationCredentialsSelected = "presentation_credentials_selected"
    /// Presentation protocol response was prepared for delivery.
    case presentationResponsePrepared = "presentation_response_prepared"
    /// The wallet finished its step. Check whether the app still needs to deliver the response.
    case presentationCompleted = "presentation_completed"
    /// Presentation failed.
    case presentationFailed = "presentation_failed"

    /// High-level workflow phase for the event.
    public var phase: WalletEventPhase {
        switch self {
        case .issuanceOfferResolved,
             .issuanceAttestationObtained,
             .issuanceTokenObtained,
             .issuanceProofSigned,
             .issuanceCredentialReceived,
             .issuanceDeferred,
             .issuanceCredentialStored,
             .issuanceCompleted,
             .issuanceFailed:
            return .issuance
        case .presentationRequestParsed,
             .presentationCredentialsSelected,
             .presentationResponsePrepared,
             .presentationCompleted,
             .presentationFailed:
            return .presentation
        }
    }

    /// High-level status for the event.
    public var status: WalletEventStatus {
        switch self {
        case .issuanceCompleted, .presentationCompleted:
            return .completed
        case .issuanceFailed, .presentationFailed:
            return .failed
        default:
            return .progress
        }
    }
}

/// High-level workflow phase for a wallet event.
public enum WalletEventPhase: Equatable, Sendable {
    /// Credential issuance workflow.
    case issuance

    /// Credential presentation workflow.
    case presentation
}

/// High-level status for a wallet event.
public enum WalletEventStatus: Equatable, Sendable {
    /// The operation is still running.
    case progress

    /// The operation completed successfully.
    case completed

    /// The operation failed.
    case failed
}
