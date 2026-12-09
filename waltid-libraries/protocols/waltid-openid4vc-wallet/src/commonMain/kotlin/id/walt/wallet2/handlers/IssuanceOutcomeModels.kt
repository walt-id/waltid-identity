package id.walt.wallet2.handlers

import id.walt.wallet2.issuance.CredentialReceiptTrustException
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import kotlinx.serialization.Transient
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Reference returned by either a deferred outcome or the retained continuation listing. */
sealed interface WalletDeferredIssuanceReference {
    /** Wallet-local delivery ID. Pass it to the deferred operation on the same wallet. */
    val id: String
}

/**
 * One deferred delivery associated with a credential configuration. Save its ID with the wallet
 * and offer session. Refresh outstanding deliveries before showing a resume action.
 *
 * @constructor Describe the original delivery and any dataset selected by the grant.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WalletDeferredCredential(
    /** Local reference for resuming this delivery. */
    override val id: String,
    /** Issuer metadata key for the requested credential configuration. */
    val credentialConfigurationId: String,
    /** Polling interval in seconds when known. Refresh the remaining wait on an early poll. */
    val intervalSeconds: Long?,
    /** Issuer-assigned dataset selected by the grant, if present. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val credentialIdentifier: String? = null,
) : WalletDeferredIssuanceReference {
    /** Describes a deferred delivery without a dataset identifier. */
    constructor(id: String, credentialConfigurationId: String, intervalSeconds: Long?) :
        this(id, credentialConfigurationId, intervalSeconds, credentialIdentifier = null)

    /** Retains the released copy contract without discarding the dataset identifier. */
    fun copy(
        id: String = this.id,
        credentialConfigurationId: String = this.credentialConfigurationId,
        intervalSeconds: Long? = this.intervalSeconds,
    ): WalletDeferredCredential = WalletDeferredCredential(id, credentialConfigurationId, intervalSeconds, credentialIdentifier)

    /** Converts a retained delivery. Throws [WalletIssuanceContinuationException] if its configuration is unknown. */
    constructor(continuation: WalletIssuanceContinuation) : this(
        continuation.id,
        continuation.credentialConfigurationId ?: throw WalletIssuanceContinuationException(listOf(continuation)),
        continuation.intervalSeconds,
        continuation.credentialIdentifier,
    )
}

/**
 * Retained issuance work. A failed local save can leave a delivery without configuration metadata.
 *
 * @constructor Describe one retained delivery without exposing a token or issuer transaction ID.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WalletIssuanceContinuation(
    /** Local reference shared with the original deferred result, if there was one. */
    override val id: String,
    /** Issuer metadata key for this delivery, when known. */
    val credentialConfigurationId: String? = null,
    /** Polling interval in seconds, when applicable. An early poll returns the remaining wait. */
    val intervalSeconds: Long? = null,
    /** Issuer dataset identifier, if the grant selected one. */
    val credentialIdentifier: String? = null,
    /** Current retained state when returned by [WalletIssuanceSessionService.listIssuanceContinuations]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val status: WalletIssuanceContinuationStatus = WalletIssuanceContinuationStatus.UNRESOLVED,
    /** Issuer display metadata only; never credential values or protocol continuation secrets. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val displayMetadataJson: String? = null,
    /** Current owner and checkpoint from a live listing. Refresh the list when absent. */
    @Transient val retention: Retention? = null,
) : WalletDeferredIssuanceReference {
    /**
     * Snapshot of the wallet holding this delivery. Match the original review by wallet and session.
     *
     * @constructor Describe whether this exact continuation reached the configured store.
     */
    data class Retention(
        /** Offer session ID. Isolated protocol requests have no offer session. */
        val sessionId: String?,
        /** False when the latest progress exists only in this open wallet. Keep it open and retry there. */
        val persisted: Boolean,
    )

    /** Describes a reference without a live checkpoint observation. */
    constructor(
        id: String,
        credentialConfigurationId: String? = null,
        intervalSeconds: Long? = null,
        credentialIdentifier: String? = null,
        status: WalletIssuanceContinuationStatus = WalletIssuanceContinuationStatus.UNRESOLVED,
        displayMetadataJson: String? = null,
    ) : this(id, credentialConfigurationId, intervalSeconds, credentialIdentifier, status, displayMetadataJson, null)

    /** Preserves the checkpoint observation when copying the same delivery. Refresh after any operation. */
    fun copy(
        id: String = this.id,
        credentialConfigurationId: String? = this.credentialConfigurationId,
        intervalSeconds: Long? = this.intervalSeconds,
        credentialIdentifier: String? = this.credentialIdentifier,
        status: WalletIssuanceContinuationStatus = this.status,
        displayMetadataJson: String? = this.displayMetadataJson,
    ): WalletIssuanceContinuation = WalletIssuanceContinuation(id, credentialConfigurationId, intervalSeconds,
        credentialIdentifier, status, displayMetadataJson, retention.takeIf { id == this.id })

    /** Copies a newly deferred reference before the wallet refreshes its current status. */
    constructor(deferred: WalletDeferredCredential) : this(
        deferred.id, deferred.credentialConfigurationId, deferred.intervalSeconds, deferred.credentialIdentifier,
    )
}

/** Last known stage. The wallet rechecks the current state and retry timing when the app resumes a delivery. */
@Serializable
enum class WalletIssuanceContinuationStatus {
    /** Refresh the retained listing to learn the current stage. */
    UNRESOLVED,
    /** Wait for the polling interval before requesting the credential from the issuer. */
    AWAITING_ISSUER,
    /** Retry the local write. The wallet already holds the issued credential. */
    AWAITING_LOCAL_SAVE,
    /** The issuer may have processed the request. Reconcile with the issuer before starting again. */
    REMOTE_OUTCOME_UNCERTAIN,
    /** Check the wallet inventory and retained work before repeating a write. */
    STORAGE_OUTCOME_UNCERTAIN,
}

/**
 * The configured-only listing encountered a delivery with no known configuration.
 *
 * @constructor Preserve the complete listing so the app can still recover each delivery.
 */
class WalletIssuanceContinuationException(
    /** Complete listing, including local saves with no known configuration ID. */
    val continuations: List<WalletIssuanceContinuation>,
) : Exception(
    "Retained local-save work has no configuration metadata; use listIssuanceContinuations."
)

/** Stable failure categories returned without protocol secrets or response bodies. */
@Serializable
enum class WalletIssuanceErrorCode {
    /** No matching operation is available here. Check the account, expiry and any prior result. */
    INVALID_SESSION,
    /** The reply failed correlation. Discard this reply and keep the pending browser authorization. */
    INVALID_CALLBACK,
    /** Correct the supplied values or choices before continuing. */
    INVALID_INPUT,
    /** Authorization or token exchange failed. Check the outcome for an allowed retry. */
    AUTHORIZATION_FAILED,
    /** The wallet could not resolve or accept the issuer configuration. */
    ISSUER_METADATA,
    /** The issuer response failed validation. Inspect the receipt trust flag on the error. */
    ISSUER_RESPONSE,
    /** A transport step failed. Only repeat a grant when the outcome permits it. */
    NETWORK,
    /** A request may have reached the issuer. Check recent results and reconcile before trying again. */
    REMOTE_OUTCOME_UNCERTAIN,
    /** A local write may have committed. Check stored IDs and pending work. */
    STORAGE_OUTCOME_UNCERTAIN,
    /** The wallet could not use the required key or produce the proof. */
    CRYPTO,
    /** The wallet could not complete a storage operation. Check which cards were already saved. */
    STORAGE,
    /** The exchange violated a protocol requirement or used an unsupported combination. */
    PROTOCOL,

    /** The wallet's issuance trust refused the issuer of a received credential. No credentials from this issuer response were stored. */
    ISSUER_NOT_TRUSTED,

    /**
     * The wallet's issuance trust could not judge the issuer: its trust source is not configured, failed or gave no
     * answer. No credentials from this issuer response were stored.
     */
    ISSUER_TRUST_UNAVAILABLE,
    /** The provider revoked this unit. Keep earlier saves and contact the provider to set up the wallet again. */
    WALLET_UNIT_REVOKED,
}

/**
 * Safe failure details. Use the code and the outcome’s retry decision for control flow.
 *
 * @constructor Describe the failure and whether this offer can still be submitted.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WalletIssuanceError(
    /** Stable failure category for handling and localization. */
    val code: WalletIssuanceErrorCode,
    /** Diagnostic summary. Avoid branching on its wording. */
    val message: String,
    /** Whether the caller may submit the same reviewed offer again after this transition. */
    val canRetryOffer: Boolean = false,
    /** True when [WalletIssuanceErrorCode.ISSUER_RESPONSE] identifies a credential rejected by the host's receipt profile. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val issuerTrustFailed: Boolean = false,
) {
    init {
        require(!issuerTrustFailed || code == WalletIssuanceErrorCode.ISSUER_RESPONSE)
    }

    /** Describes an error without a receipt trust failure. */
    constructor(code: WalletIssuanceErrorCode, message: String, canRetryOffer: Boolean = false) :
        this(code, message, canRetryOffer, false)

    /** Describes an error that does not allow another submission of the offer. */
    constructor(code: WalletIssuanceErrorCode, message: String) : this(code, message, false, false)

    /** Preserves the released copy signatures and the detail for an issuer-response failure. */
    fun copy(
        code: WalletIssuanceErrorCode = this.code,
        message: String = this.message,
        canRetryOffer: Boolean = this.canRetryOffer,
    ): WalletIssuanceError = WalletIssuanceError(
        code, message, canRetryOffer, issuerTrustFailed && code == WalletIssuanceErrorCode.ISSUER_RESPONSE,
    )

    /** Changes the category or message while preserving the offer retry decision. */
    fun copy(code: WalletIssuanceErrorCode = this.code, message: String = this.message): WalletIssuanceError =
        copy(code, message, canRetryOffer)
}

/** The only transition the wallet can retry after an issuance failure. */
enum class IssuanceRetry {
    /**
     * Reopen the offer and reuse any accepted choices. After a dismissed token proof,
     * start a fresh browser authorization for the authorization-code grant. Never replay the old return.
     * A retry can still fail. For example, `invalid_grant` can mean the grant expired.
     */
    OFFER,
    /** Ask the holder to approve the remaining proofs on the original session. */
    SIGNING,
}

/**
 * Terminal or pending result of an issuance-session transition.
 *
 * For each saved ID, look up its configuration and granted dataset in the live result's `storedTargets`.
 * Protect any association the app needs to retain. The shared JSON format and 24-hour history omit
 * this mapping. See [Record Partial Results](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#record-partial-results).
 */
@Serializable
sealed interface WalletIssuanceOutcome {
    /** Original offer session. Empty only when a failed delivery lookup could not establish its owner. */
    val sessionId: String

    /**
     * The wallet saved all credentials returned by this operation.
     *
     * @constructor Associate the original offer with the saved wallet records.
     */
    @Serializable
    @SerialName("stored")
    data class Stored(
        /** Original offer session, including when completing a deferred delivery. */
        override val sessionId: String,
        /** Local IDs of the saved credentials. Use these to read the wallet inventory. */
        val credentialIds: List<String>,
        /** Configuration and granted dataset by saved ID in this live result. Absent entries have unknown attribution. */
        @Transient val storedTargets: Map<String, CredentialIssuanceTarget> = emptyMap(),
    ) : WalletIssuanceOutcome {
        /** Describes progress when only the saved IDs are known. */
        constructor(sessionId: String, credentialIds: List<String>) :
            this(sessionId, credentialIds, emptyMap())

        /** Keeps known targets for the same session and saved IDs. */
        fun copy(
            sessionId: String = this.sessionId,
            credentialIds: List<String> = this.credentialIds,
        ): Stored = Stored(sessionId, credentialIds,
            storedTargets.filterKeys { sessionId == this.sessionId && it in credentialIds })

        init { require(storedTargets.keys.all { it in credentialIds }) }

        /** Omits private session, delivery and dataset references. */
        override fun toString(): String = "Stored(saved=${credentialIds.size})"
    }

    /**
     * At least one delivery remains outstanding. Some credentials can already be available.
     *
     * @constructor Report saved credentials alongside deliveries that need further work.
     */
    @Serializable
    @SerialName("deferred")
    data class Deferred(
        /** Original offer session. Save it alongside each delivery ID. */
        override val sessionId: String,
        /** Local IDs already saved by this operation. */
        val storedCredentialIds: List<String>,
        /** Independent deliveries. Resume each by its own wallet-local ID. */
        val credentials: List<WalletDeferredCredential>,
        /** Configuration and granted dataset by saved ID in this live result. Absent entries have unknown attribution. */
        @Transient val storedTargets: Map<String, CredentialIssuanceTarget> = emptyMap(),
    ) : WalletIssuanceOutcome {
        /** Describes progress when only the saved IDs are known. */
        constructor(sessionId: String, storedCredentialIds: List<String>, credentials: List<WalletDeferredCredential>) :
            this(sessionId, storedCredentialIds, credentials, emptyMap())

        /** Keeps known targets for the same session and saved IDs. */
        fun copy(
            sessionId: String = this.sessionId,
            storedCredentialIds: List<String> = this.storedCredentialIds,
            credentials: List<WalletDeferredCredential> = this.credentials,
        ): Deferred = Deferred(sessionId, storedCredentialIds, credentials,
            storedTargets.filterKeys { sessionId == this.sessionId && it in storedCredentialIds })

        init { require(storedTargets.keys.all { it in storedCredentialIds }) }

        /** Omits private session, delivery and dataset references. */
        override fun toString(): String = "Deferred(saved=${storedCredentialIds.size})"
    }

    /**
     * The holder declined this step. Previously saved credentials and separate deliveries can remain.
     *
     * @constructor Identify the offer that was declined.
     */
    @Serializable
    @SerialName("cancelled")
    data class Cancelled(
        /** Original offer session for the cancelled step. */
        override val sessionId: String,
    ) : WalletIssuanceOutcome

    /**
     * This step failed. Show any saved credentials and outstanding deliveries before offering a retry.
     *
     * @constructor Preserve partial progress and the single retry the wallet can offer, if any.
     */
    @Serializable
    @SerialName("failed")
    data class Failed(
        /** Original offer session. Empty if a failed lookup could not identify the owning offer. */
        override val sessionId: String,
        /** Failure category and safe explanation. */
        val error: WalletIssuanceError,
        /** Local IDs known to have been saved despite the failure. */
        val storedCredentialIds: List<String> = emptyList(),
        /** Retained deliveries, including work that only needs a local save. */
        val deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
        /** Additional details from the credential issuance step, when available. */
        val failure: CredentialIssuanceFailure? = null,
        /** Whether the holder can explicitly retry signing with this session ID. */
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val signingApprovalRequired: Boolean = false,
        /** Configuration and granted dataset by saved ID in this live result. Absent entries have unknown attribution. */
        @Transient val storedTargets: Map<String, CredentialIssuanceTarget> = emptyMap(),
    ) : WalletIssuanceOutcome {
        /** The available retry, or null when neither the offer nor signing can be retried. */
        val retry: IssuanceRetry?
            get() = when {
                signingApprovalRequired -> IssuanceRetry.SIGNING
                error.canRetryOffer -> IssuanceRetry.OFFER
                else -> null
            }

        init {
            require(storedTargets.keys.all { it in storedCredentialIds })
            require(!signingApprovalRequired || !error.canRetryOffer) {
                "An issuance offer cannot be resubmitted while signing approval is required"
            }
        }

        /** Omits private session, delivery and dataset references. */
        override fun toString(): String = "Failed(code=${error.code}, saved=${storedCredentialIds.size}, retry=$retry)"

        /** Describes a failure when only the saved IDs are known. */
        constructor(
            sessionId: String,
            error: WalletIssuanceError,
            storedCredentialIds: List<String> = emptyList(),
            deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
            failure: CredentialIssuanceFailure? = null,
            signingApprovalRequired: Boolean = false,
        ) : this(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired, emptyMap())

        /** Keeps known targets for the same session and saved IDs when updating retry or delivery details. */
        fun copy(
            sessionId: String = this.sessionId,
            error: WalletIssuanceError = this.error,
            storedCredentialIds: List<String> = this.storedCredentialIds,
            deferredCredentials: List<WalletIssuanceContinuation> = this.deferredCredentials,
            failure: CredentialIssuanceFailure? = this.failure,
            signingApprovalRequired: Boolean = this.signingApprovalRequired,
        ): Failed = Failed(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired,
            storedTargets.filterKeys { sessionId == this.sessionId && it in storedCredentialIds })

        /** Describes partial progress without a pending signing approval. */
        constructor(
            sessionId: String,
            error: WalletIssuanceError,
            storedCredentialIds: List<String> = emptyList(),
            deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
            failure: CredentialIssuanceFailure? = null,
        ) : this(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired = false)

        /** Describes a failure without a pending target or delivery. */
        constructor(
            sessionId: String,
            error: WalletIssuanceError,
            storedCredentialIds: List<String> = emptyList(),
        ) : this(sessionId, error, storedCredentialIds, deferredCredentials = emptyList(), failure = null)

        /** Retains the released copy contract and all newly retained progress. */
        fun copy(
            sessionId: String = this.sessionId,
            error: WalletIssuanceError = this.error,
            storedCredentialIds: List<String> = this.storedCredentialIds,
        ): Failed = copy(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired)

        /** Updates partial progress while keeping the signing decision. */
        fun copy(
            sessionId: String = this.sessionId,
            error: WalletIssuanceError = this.error,
            storedCredentialIds: List<String> = this.storedCredentialIds,
            deferredCredentials: List<WalletIssuanceContinuation> = this.deferredCredentials,
            failure: CredentialIssuanceFailure? = this.failure,
        ): Failed = copy(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired)
    }
}

internal class IssuanceStageException(
    val code: WalletIssuanceErrorCode,
    cause: Throwable? = null,
    val failure: CredentialIssuanceFailure? = null,
    val receiptFailure: CredentialReceiptTrustException? = null,
    val publicMessage: String? = null,
) : Exception(publicMessage ?: code.name, cause)
