package id.walt.walletdemo.compose.logic

enum class WalletDemoIssuanceGrant { PreAuthorizedCode, AuthorizationCode }

data class WalletDemoHolderBinding(val keyId: String, val did: String? = null) {
    init { require(keyId.isNotBlank()) }
}

sealed interface WalletDemoCredentialHolders {
    data class Existing(val bindings: List<WalletDemoHolderBinding>) : WalletDemoCredentialHolders
    data class NewKeys(val count: Int) : WalletDemoCredentialHolders
}

data class WalletDemoCredentialSelection(
    val credentialConfigurationId: String,
    val holders: WalletDemoCredentialHolders,
) {
    init {
        require(credentialConfigurationId.isNotBlank())
    }
}

data class WalletDemoIssuanceSession(
    val id: String,
    val grant: WalletDemoIssuanceGrant,
    val preview: WalletDemoOfferPreview,
    val registeredRedirectUri: String? = null,
)

data class WalletDemoIssuanceReview(
    val session: WalletDemoIssuanceSession,
    val copyCounts: Map<String, Int>,
)

data class WalletDemoIssuanceAuthorization(
    val id: String,
    val url: String,
    val state: String? = null,
)

data class WalletDemoDeferredCredential(
    val id: String,
    val credentialConfigurationId: String? = null,
    val intervalSeconds: Long?,
    val credentialIdentifier: String? = null,
    val status: WalletDemoContinuationStatus = WalletDemoContinuationStatus.Unresolved,
    val displayMetadataJson: String? = null,
    val sessionId: String? = null,
    /** null means the caller has not observed retention yet. */
    val persisted: Boolean? = null,
)

enum class WalletDemoContinuationStatus {
    Unresolved, Unavailable, AwaitingIssuer, AwaitingLocalSave, RemoteOutcomeUncertain, StorageOutcomeUncertain;

    val canResume: Boolean get() = this == AwaitingIssuer || this == AwaitingLocalSave
}

fun WalletDemoDeferredCredential.credentialDisplay(preferredLocales: List<String> = platformPreferredLocales()): WalletDemoMetadataDisplay? =
    StoredCredentialMetadataParser.credentialDisplay(displayMetadataJson, preferredLocales)

enum class WalletDemoIssuanceFailureKind { General, IssuerTrust, InvalidCallback, Storage, RemoteOutcomeUncertain, StorageOutcomeUncertain, WalletUnitRevoked }

data class WalletDemoIssuanceProblem(
    val message: String,
    val kind: WalletDemoIssuanceFailureKind = WalletDemoIssuanceFailureKind.General,
    val failedTargetCount: Int = 0,
    val notAttemptedTargetCount: Int = 0,
)

/** The result belongs to this request; older retained work is not attributed to its issuer. */
data class WalletDemoIssuanceReceipt(
    val issuer: WalletDemoIssuerMetadata? = null,
    val pendingIds: Set<String> = emptySet(),
    val problem: WalletDemoIssuanceProblem? = null,
    val detailsError: String? = null,
    val pendingReview: WalletDemoIssuanceOutcome.Failed? = null,
    val sessionId: String? = null,
    val problemDeliveryId: String? = null,
) {
    fun contains(delivery: WalletDemoDeferredCredential): Boolean = delivery.id in pendingIds &&
        (sessionId == null || delivery.sessionId == null || sessionId == delivery.sessionId)
}

sealed interface WalletDemoIssuanceRetry {
    val sessionId: String
    data class Offer(override val sessionId: String, val registeredRedirectUri: String? = null) : WalletDemoIssuanceRetry
    data class Signing(override val sessionId: String, val targets: List<String> = emptyList()) : WalletDemoIssuanceRetry
}

/** Preserve the registration when restoring an offer. The next approval starts a new authorization. */
internal fun WalletDemoIssuanceOutcome.withBrowserRegistration(redirectUri: String?): WalletDemoIssuanceOutcome {
    val offer = (this as? WalletDemoIssuanceOutcome.Failed)?.retry as? WalletDemoIssuanceRetry.Offer ?: return this
    return if (redirectUri == null) this else copy(retry = offer.copy(registeredRedirectUri = redirectUri))
}

sealed interface WalletDemoIssuanceOutcome {
    /** An unrelated reply or failed session read can leave the original browser return pending. */
    val retainsBrowserAuthorization: Boolean
        get() = this is Failed && (kind == WalletDemoIssuanceFailureKind.InvalidCallback ||
            (kind == WalletDemoIssuanceFailureKind.Storage && retry == null && storedCredentialIds.isEmpty() && deferredCredentials.isEmpty()))

    data class Stored(val credentialIds: List<String>) : WalletDemoIssuanceOutcome
    data class Deferred(
        val storedCredentialIds: List<String>,
        val credentials: List<WalletDemoDeferredCredential> = emptyList(),
    ) : WalletDemoIssuanceOutcome
    data object Cancelled : WalletDemoIssuanceOutcome
    data class Failed(
        val message: String,
        val storedCredentialIds: List<String> = emptyList(),
        val deferredCredentials: List<WalletDemoDeferredCredential> = emptyList(),
        val retry: WalletDemoIssuanceRetry? = null,
        val failedTargetCount: Int = 0,
        val notAttemptedTargetCount: Int = 0,
        val kind: WalletDemoIssuanceFailureKind = WalletDemoIssuanceFailureKind.General,
        val failedConfigurationId: String? = null,
    ) : WalletDemoIssuanceOutcome {
        val offerConsumed: Boolean get() = retry == null
        val signing: WalletDemoIssuanceRetry.Signing? get() = retry as? WalletDemoIssuanceRetry.Signing
        val remainingSigningTargets: List<String> get() = signing?.targets.orEmpty()
    }
}

fun WalletDemoIssuanceOutcome.withRevocationMessage(preview: WalletDemoOfferPreview?, copies: Map<String, Int>): WalletDemoIssuanceOutcome {
    if (this !is WalletDemoIssuanceOutcome.Failed || kind != WalletDemoIssuanceFailureKind.WalletUnitRevoked) return this
    val offered = preview?.offeredCredentials.orEmpty()
    val credential = if (failedConfigurationId != null) offered.firstOrNull { it.configurationId == failedConfigurationId }
        else offered.singleOrNull { (copies[it.configurationId] ?: 1) > 0 }
    return copy(message = WalletDisplayText.walletUnitRevoked(credential?.display?.name?.trim()?.takeIf(String::isNotEmpty)))
}

/** A failed read before approval can leave the existing review in place without new target details. */
fun WalletDemoIssuanceOutcome.Failed.signingReviewAfter(
    previous: WalletDemoIssuanceOutcome.Failed?,
    evidence: DeliveryEvidence,
): WalletDemoIssuanceOutcome.Failed? = when {
    signing == null -> null
    remainingSigningTargets.isNotEmpty() -> this
    else -> previous?.withPendingDeliveries(evidence)?.copy(message = message)
}

fun WalletDemoIssuanceOutcome.signingDeclineError(): String? = when (this) {
    WalletDemoIssuanceOutcome.Cancelled -> null
    is WalletDemoIssuanceOutcome.Failed -> message
    else -> "Could not decline signing."
}

fun WalletDemoIssuanceOutcome.Failed.problem() =
    WalletDemoIssuanceProblem(message, kind, failedTargetCount, notAttemptedTargetCount)

/** Read from the current wallet for one offer. A grant receipt cannot confirm another delivery. */
data class WalletDemoDeliveryResult(val deliveryId: String, val saved: List<String>, val complete: Boolean)

class DeliveryEvidence(results: List<WalletDemoDeliveryResult>) {
    val savedIds = results.flatMap { it.saved }.distinct()
    val completed = results.filter { it.complete && it.saved.isNotEmpty() }.map { it.deliveryId }.toSet()

    fun reconcile(receipt: WalletDemoIssuanceReceipt): WalletDemoIssuanceReceipt = receipt.copy(
        pendingIds = receipt.pendingIds - completed,
        problem = receipt.problem.takeUnless { receipt.problemDeliveryId in completed },
        detailsError = null,
    )
}

suspend fun deliveryEvidence(
    sessionId: String?, expected: Set<String>, read: suspend (String) -> List<WalletDemoDeliveryResult>,
): DeliveryEvidence {
    if (sessionId.isNullOrBlank() || expected.isEmpty()) return DeliveryEvidence(emptyList())
    return try {
        DeliveryEvidence(read(sessionId).filter { it.deliveryId in expected })
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        DeliveryEvidence(emptyList())
    }
}

internal fun WalletDemoIssuanceOutcome.Failed.withPendingDeliveries(evidence: DeliveryEvidence) = copy(
    storedCredentialIds = (storedCredentialIds + evidence.savedIds).distinct(),
    deferredCredentials = deferredCredentials.filterNot { it.id in evidence.completed },
)

fun WalletDemoIssuanceOutcome.withContinuations(
    latest: List<WalletDemoDeferredCredential>?,
    resuming: WalletDemoDeferredCredential? = null,
    signingReview: WalletDemoIssuanceOutcome.Failed? = null,
    evidence: DeliveryEvidence = DeliveryEvidence(emptyList()),
): WalletDemoIssuanceOutcome {
    val byId = latest.orEmpty().associateBy { it.id }
    val earlier = signingReview?.deferredCredentials.orEmpty()
    val saved = signingReview?.storedCredentialIds.orEmpty() + evidence.savedIds
    fun updated(items: List<WalletDemoDeferredCredential>): List<WalletDemoDeferredCredential> {
        val expected = (earlier + listOfNotNull(resuming) + items).associateBy { it.id }
        return expected.values.filterNot { it.id in evidence.completed }.map { item ->
            val owner = resuming?.takeIf { it.id == item.id }?.sessionId ?: item.sessionId ?: signingReview?.retry?.sessionId
            val retained = byId[item.id]?.takeIf { owner == null || it.sessionId == null || owner == it.sessionId }
            val uncertain = if (item.id == resuming?.id) when ((this as? WalletDemoIssuanceOutcome.Failed)?.kind) {
                WalletDemoIssuanceFailureKind.RemoteOutcomeUncertain -> WalletDemoContinuationStatus.RemoteOutcomeUncertain
                WalletDemoIssuanceFailureKind.StorageOutcomeUncertain -> WalletDemoContinuationStatus.StorageOutcomeUncertain
                else -> null
            } else null
            // The result identifies pending work. Only a current listing can authorize another attempt.
            val fallback = when {
                item.status == WalletDemoContinuationStatus.RemoteOutcomeUncertain ||
                    item.status == WalletDemoContinuationStatus.StorageOutcomeUncertain -> item.status
                items.none { it.id == item.id } -> WalletDemoContinuationStatus.Unavailable
                else -> WalletDemoContinuationStatus.Unresolved
            }
            item.copy(
                status = retained?.status?.takeUnless { it == WalletDemoContinuationStatus.Unresolved } ?: uncertain ?: fallback,
                displayMetadataJson = retained?.displayMetadataJson ?: item.displayMetadataJson,
                sessionId = retained?.sessionId ?: owner,
                persisted = retained?.persisted ?: item.persisted,
            )
        }
    }
    fun delivery(ids: List<String>, pending: List<WalletDemoDeferredCredential>): WalletDemoIssuanceOutcome {
        val confirmed = (saved + ids).distinct()
        return if (pending.isEmpty() && confirmed.isNotEmpty()) WalletDemoIssuanceOutcome.Stored(confirmed)
        else WalletDemoIssuanceOutcome.Deferred(confirmed, pending)
    }
    return when (this) {
        is WalletDemoIssuanceOutcome.Stored -> if (signingReview == null) this else delivery(credentialIds, updated(emptyList()))
        is WalletDemoIssuanceOutcome.Deferred -> delivery(storedCredentialIds, updated(credentials))
        is WalletDemoIssuanceOutcome.Failed -> copy(
            storedCredentialIds = (saved + storedCredentialIds).distinct(),
            deferredCredentials = updated(deferredCredentials),
        )
        WalletDemoIssuanceOutcome.Cancelled -> this
    }
}

// Only a failed lookup proves that this attempt never reached acceptance.
internal class ReviewedOfferReadFailure(message: String) : Exception(message)

internal class ReviewedOfferUnavailable(
    val outcome: WalletDemoIssuanceOutcome.Failed = WalletDemoIssuanceOutcome.Failed("The offer is no longer available."),
) : Exception(outcome.message)
