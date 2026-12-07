package id.waltid.openid4vp.wallet.presentation

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Trusted host review check scoped to one presentation attempt, never a serialized request policy.
 * Used before proof creation and again after native authorization/signing, before delivery.
 * @param checkIdTokenSubject Checks the identity immediately before ID token signing. Receives null
 * if the expected identity can no longer be resolved. Throw to invalidate the holder’s review.
 * @param requireCurrent Rechecks the holder's reviewed selection and advisories.
 */
class PresentationReviewGuard(
    private val checkIdTokenSubject: (SelfIssuedIdTokenSubject?) -> Unit,
    private val requireCurrent: suspend () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** For callers that check only the current selection and advisories. */
    constructor(requireCurrent: suspend () -> Unit) : this({}, requireCurrent)

    companion object Key : CoroutineContext.Key<PresentationReviewGuard>

    /** Recheck the review after a suspension that could have changed what the holder approved. */
    suspend fun check() { requireCurrent() }

    internal fun checkSubject(actual: SelfIssuedIdTokenSubject?) = checkIdTokenSubject(actual)
}

internal suspend fun requireCurrentPresentationReview() {
    currentCoroutineContext()[PresentationReviewGuard]?.check()
}
