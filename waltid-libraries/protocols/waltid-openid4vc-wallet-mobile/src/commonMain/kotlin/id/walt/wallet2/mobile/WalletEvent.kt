package id.walt.wallet2.mobile

import id.walt.wallet2.data.WalletSessionEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * High-level protocol flow that emitted a [WalletEvent].
 */
public enum class WalletEventPhase {
    /** Credential issuance flow. */
    Issuance,

    /** Credential presentation flow. */
    Presentation,
}

/**
 * Progress state represented by a [WalletEvent].
 */
public enum class WalletEventStatus {
    /** The flow is still running. */
    Progress,

    /** The emitting operation reported success. A platform handoff may still be required. */
    Completed,

    /** The operation reported a failure. Earlier storage or transmission may already have occurred. */
    Failed,
}

/**
 * A live update from [Wallet.events]. Operations can overlap and collectors can miss events.
 * Use each call's result for stored IDs, pending work and delivery instructions.
 */
public enum class WalletEvent(
    /** Stable event identifier for logging and persistence. */
    public val identifier: String,
    /** Whether issuance or presentation emitted this event. Concurrent operations can share a phase. */
    public val phase: WalletEventPhase,
    /** Progress within the emitting flow. Use the operation result to decide what was stored or delivered. */
    public val status: WalletEventStatus,
) {
    /** The wallet resolved the offer for review. The holder has yet to accept it. */
    IssuanceOfferResolved("issuance_offer_resolved", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** The flow obtained attestation material for a request. The server may still reject it. */
    IssuanceAttestationObtained("issuance_attestation_obtained", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** The authorization server issued an access token. Credential delivery is still pending. */
    IssuanceTokenObtained("issuance_token_obtained", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** A credential proof was generated for a target. The issuer may still reject the request. */
    IssuanceProofSigned("issuance_proof_signed", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** The issuer returned credential data. Check the outcome for validation and storage. */
    IssuanceCredentialReceived("issuance_credential_received", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** The issuer deferred delivery. Use the outcome or [Wallet.listDeferredIssuance] to find retained work. */
    IssuanceDeferred("issuance_deferred", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /** The wallet saved a credential. Check the outcome for its ID and other targets. */
    IssuanceCredentialStored("issuance_credential_stored", WalletEventPhase.Issuance, WalletEventStatus.Progress),
    /**
     * An issuance step finished successfully. Use its outcome to identify stored credentials and outstanding
     * work.
     */
    IssuanceCompleted("issuance_completed", WalletEventPhase.Issuance, WalletEventStatus.Completed),
    /** Issuance reported a failure. Check stored and pending work before retrying. */
    IssuanceFailed("issuance_failed", WalletEventPhase.Issuance, WalletEventStatus.Failed),
    /** The wallet parsed the request. Trust checks and holder review may still be pending. */
    PresentationRequestParsed("presentation_request_parsed", WalletEventPhase.Presentation, WalletEventStatus.Progress),
    /** The wallet found or selected credentials. This event alone establishes neither consent nor delivery. */
    PresentationCredentialsSelected("presentation_credentials_selected", WalletEventPhase.Presentation, WalletEventStatus.Progress),
    /** The host must deliver the prepared URL or form from the presentation result. */
    PresentationResponsePrepared("presentation_response_prepared", WalletEventPhase.Presentation, WalletEventStatus.Progress),
    /**
     * The flow reported success. Check the result for the response or platform handoff and confirm acceptance
     * with the verifier.
     */
    PresentationCompleted("presentation_completed", WalletEventPhase.Presentation, WalletEventStatus.Completed),
    /**
     * Response preparation or delivery failed. Check the result before assuming whether data left the device.
     */
    PresentationFailed("presentation_failed", WalletEventPhase.Presentation, WalletEventStatus.Failed),
}

internal fun walletEventStream(): MutableSharedFlow<WalletEvent> = MutableSharedFlow(
    extraBufferCapacity = 32,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
)

internal fun WalletSessionEvent.toWalletEvent(): WalletEvent? =
    when (this) {
        WalletSessionEvent.issuance_offer_resolved -> WalletEvent.IssuanceOfferResolved
        WalletSessionEvent.issuance_attestation_obtained -> WalletEvent.IssuanceAttestationObtained
        WalletSessionEvent.issuance_token_obtained -> WalletEvent.IssuanceTokenObtained
        WalletSessionEvent.issuance_proof_signed -> WalletEvent.IssuanceProofSigned
        WalletSessionEvent.issuance_credential_received -> WalletEvent.IssuanceCredentialReceived
        WalletSessionEvent.issuance_deferred -> WalletEvent.IssuanceDeferred
        WalletSessionEvent.issuance_credential_stored -> WalletEvent.IssuanceCredentialStored
        WalletSessionEvent.issuance_completed -> WalletEvent.IssuanceCompleted
        WalletSessionEvent.issuance_failed -> WalletEvent.IssuanceFailed
        WalletSessionEvent.presentation_request_parsed -> WalletEvent.PresentationRequestParsed
        WalletSessionEvent.presentation_credentials_selected -> WalletEvent.PresentationCredentialsSelected
        WalletSessionEvent.presentation_response_prepared -> WalletEvent.PresentationResponsePrepared
        // The server event vocabulary also includes steps that mobile flows never emit.
        WalletSessionEvent.presentation_signed, WalletSessionEvent.presentation_submitted -> null
        WalletSessionEvent.presentation_completed -> WalletEvent.PresentationCompleted
        WalletSessionEvent.presentation_failed -> WalletEvent.PresentationFailed
    }
