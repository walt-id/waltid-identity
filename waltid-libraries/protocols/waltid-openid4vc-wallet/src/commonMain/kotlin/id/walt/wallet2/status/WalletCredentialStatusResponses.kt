package id.walt.wallet2.status

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.CredentialStatusPresentationData
import id.walt.wallet2.data.HolderKeyBinding
import id.walt.wallet2.handlers.BuildVpTokenRequest
import id.walt.wallet2.handlers.SendAuthorizationResponseRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

/**
 * Full credential and local status for an authorized HTTP caller. Protect the payload and holder binding.
 *
 * @constructor Use [toResponse] to keep evidence, display and evaluation time consistent.
 */
@Serializable
data class WalletCredentialResponse(
    /** Wallet-local record ID. Scope it to the owning wallet and store. */
    val id: String,
    /** Full parsed credential. Protect its signed data and personal claims. */
    val credential: DigitalCredential,
    /** Optional display label. Labels can repeat or change. */
    val label: String? = null,
    /** Time the wallet stored this record, if known. */
    val addedAt: Instant? = null,
    /** Optional app and issuer metadata. Keep it separate from signed claims. */
    val metadata: JsonObject? = null,
    /** Optional proof-of-possession binding. The wallet checks it again before use. */
    val holderKeyBinding: HolderKeyBinding? = null,
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Producer interpretation of the returned status at [statusEvaluatedAt][WalletCredentialResponse.statusEvaluatedAt]. */
    val statusPresentation: CredentialStatusPresentationData,
    /** Instant used for the accompanying freshness and coverage assessment. */
    val statusEvaluatedAt: Instant,
)

/**
 * HTTP list row with local status and no signed payload.
 *
 * @constructor Use [toMetadataResponse] to preserve the originating record and assessment.
 */
@Serializable
data class WalletCredentialMetadataResponse(
    /** Wallet-local record ID. Scope it to the owning wallet and store. */
    val id: String,
    /** Credential format identifier, for example `dc+sd-jwt`. */
    val format: String,
    /** Issuer identifier when available. Displaying it does not establish trust. */
    val issuer: String? = null,
    /** Credential subject identifier, if available. Treat it as personal data. */
    val subject: String? = null,
    /** Optional display label. Labels can repeat or change. */
    val label: String? = null,
    /** Time the wallet stored this record, if known. */
    val addedAt: Instant? = null,
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Producer interpretation of the returned status at [statusEvaluatedAt][WalletCredentialMetadataResponse.statusEvaluatedAt]. */
    val statusPresentation: CredentialStatusPresentationData,
    /** Instant used for the accompanying freshness and coverage assessment. */
    val statusEvaluatedAt: Instant,
)

/** Projects the full credential and dated assessment for an authorized HTTP response. */
fun WalletCredentialRead.toResponse(): WalletCredentialResponse = WalletCredentialResponse(
    credential.id, credential.credential, credential.label, credential.addedAt, credential.metadata,
    credential.holderKeyBinding, reference, status, presentation.toData(), evaluatedAt,
)

/** Omits signed bytes and holder binding while preserving the dated assessment. */
fun WalletCredentialRead.toMetadataResponse(): WalletCredentialMetadataResponse = WalletCredentialMetadataResponse(
    credential.id, credential.credential.format, credential.credential.issuer, credential.credential.subject,
    credential.label, credential.addedAt, reference, status, presentation.toData(), evaluatedAt,
)

/**
 * HTTP request to check stored references. Callers cannot supply a status URL.
 *
 * @constructor Omit credentials for all records or select 1 through 100 distinct store references.
 */
@Serializable
data class RefreshCredentialStatusesRequest(
    /** Null selects all. Otherwise supply 1 through 100 distinct references in this wallet. */
    val credentials: Set<WalletCredentialReference>? = null,
    /** Due-only by default. Force can revalidate eligible fresh records. */
    val mode: CredentialStatusRefreshMode = CredentialStatusRefreshMode.IF_DUE,
    /** Optional opaque handle for one authorized active review. Discard it on expiry, lock or account change. */
    val statusContext: String? = null,
) {
    init { require(credentials == null || credentials.isNotEmpty() && credentials.size <= 100) }
}

/**
 * HTTP request to build a presentation under the displayed status decision.
 *
 * @constructor Pair the exact reviewed selection with its revisions and any active context.
 */
@Serializable
data class StatusReviewedBuildVpTokenRequest(
    /** Underlying presentation operation approved by the holder. */
    val request: BuildVpTokenRequest,
    /** Map every selected credential ID to its exact displayed advisory revision. */
    val reviewedStatus: Map<String, String>,
    /** Optional opaque handle for one authorized active review. Discard it on expiry, lock or account change. */
    val statusContext: String? = null,
)

/**
 * HTTP request to send a response under the displayed status decision.
 *
 * @constructor Bind 1 through 100 selected IDs to their reviewed revisions and any active context.
 */
@Serializable
data class StatusReviewedSendResponseRequest(
    /** Underlying presentation operation approved by the holder. */
    val request: SendAuthorizationResponseRequest,
    /** Nonempty set of wallet-local IDs included in the approved response. */
    val selectedCredentialIds: Set<String>,
    /** Map every selected credential ID to its exact displayed advisory revision. */
    val reviewedStatus: Map<String, String>,
    /** Optional opaque handle for one authorized active review. Discard it on expiry, lock or account change. */
    val statusContext: String? = null,
) { init { require(selectedCredentialIds.isNotEmpty() && selectedCredentialIds.size <= 100) } }

/**
 * HTTP signal to reload status and obtain fresh consent before retrying.
 *
 * @constructor Use the default stable code for a stale review.
 */
@Serializable
data class CredentialStatusReviewChangedResponse(
    /** Stable machine-readable signal for the host to request another review. */
    val code: String = "credential_status_review_changed",
)

/**
 * Opaque handle to a bounded active review. Authenticate and authorize the wallet separately on every use.
 *
 * @constructor Return only the context identifier and its expiry to the authorized caller.
 */
@Serializable
data class CredentialStatusContext(
    /** Private opaque review identifier, scoped to the same authorized wallet. */
    val id: String,
    /** Discard the context and restart the review by this time. */
    val expiresAt: Instant,
)

/**
 * One HTTP refresh result with a dated assessment. Check individual references even after completion.
 *
 * @constructor Compute the presentation and error indicator from the returned status.
 */
@Serializable
data class WalletCredentialStatusRefreshResponse(
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Work disposition. A completed attempt can still contain failed checks. */
    val outcome: CredentialStatusRefreshOutcome,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Producer interpretation of the accompanying evidence at the response evaluation time. */
    val presentation: CredentialStatusPresentationData,
    /** Instant used to evaluate freshness across this result. */
    val evaluatedAt: Instant,
    /** Whether discovery, malformed references, failed checks or conflicts require attention. */
    val hasCheckErrors: Boolean,
    /** Optional opaque handle for one authorized active review. Discard it on expiry, lock or account change. */
    val statusContext: CredentialStatusContext? = null,
)

/**
 * Transport projection of local state. A decoded response cannot establish trust or replace wallet evidence.
 *
 * @constructor Keep all entries at the same evaluation time. Include a context only for a live review.
 */
@Serializable
data class WalletCredentialStatusSnapshotResponse(
    /** Instant used to evaluate freshness across this result. */
    val evaluatedAt: Instant,
    /** Store-scoped records in this wallet. */
    val credentials: List<WalletCredentialStatusResponse>,
    /** Records with an active check in this service when the snapshot was built. */
    val refreshing: Set<WalletCredentialReference> = emptySet(),
    /** Earliest useful due check, or null if none is known. The host owns scheduling. */
    val nextRefreshAt: Instant? = null,
    /** Optional opaque handle for one authorized active review. Discard it on expiry, lock or account change. */
    val statusContext: CredentialStatusContext? = null,
)

/**
 * One transport assessment in a dated wallet snapshot.
 *
 * @constructor Derive presentation from the same status and enclosing evaluation time.
 */
@Serializable
data class WalletCredentialStatusResponse(
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Producer interpretation of the accompanying evidence at the response evaluation time. */
    val presentation: CredentialStatusPresentationData,
)

/** Projects status, active checks and the next due time. The transport attaches its review context separately. */
fun WalletCredentialStatusSnapshot.toResponse(): WalletCredentialStatusSnapshotResponse = WalletCredentialStatusSnapshotResponse(
    evaluatedAt, credentials.map { WalletCredentialStatusResponse(it.reference, it.status, it.presentation.toData()) },
    refreshing, nextRefreshAt,
)
