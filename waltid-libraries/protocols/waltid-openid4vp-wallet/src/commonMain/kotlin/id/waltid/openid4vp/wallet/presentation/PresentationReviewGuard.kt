package id.waltid.openid4vp.wallet.presentation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Trusted host review check scoped to one presentation attempt, never a serialized request policy.
 * Used before proof creation and again after native authorization/signing, before delivery.
 * Existing callers without a guard retain their existing behavior.
 */
class PresentationReviewGuard(private val requireCurrent: suspend () -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PresentationReviewGuard>
    suspend fun check() { requireCurrent() }
}

internal suspend fun requireCurrentPresentationReview() {
    currentCoroutineContext()[PresentationReviewGuard]?.check()
}

/** Retain the verified deadline and refresh expired status evidence without replacing the reviewed request. */
suspend fun <T> withRegistrationValidity(
    expiresAt: Instant?,
    clock: Clock = Clock.System,
    recheckStatus: (suspend () -> Unit)? = null,
    checkAfter: (T) -> Boolean = { true },
    block: suspend () -> T,
): T {
    if (expiresAt == null && recheckStatus == null) return block()
    val hostGuard = currentCoroutineContext()[PresentationReviewGuard]
    return withContext(PresentationReviewGuard {
        hostGuard?.check()
        requireCurrentRegistration(expiresAt, clock.now())
        recheckStatus?.let { check ->
            check()
            requireCurrentRegistration(expiresAt, clock.now())
        }
    }) {
        requireCurrentPresentationReview()
        block().also { result ->
            // A completed HTTP dispatch has already disclosed the response; preserve its actual outcome.
            if (checkAfter(result)) requireCurrentPresentationReview()
        }
    }
}

internal fun requireCurrentRegistration(expiresAt: Instant?, now: Instant) {
    require(expiresAt == null || now < expiresAt) { "Relying-party registration expired; preview the request again" }
}
