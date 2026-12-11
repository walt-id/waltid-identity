package id.waltid.openid4vp.wallet.presentation

import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.Signer
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Trusted host review check scoped to one presentation attempt, never a serialized request policy.
 * Used before proof creation and again after native authorization/signing, before delivery.
 * @param checkIdTokenSubject Checks the identity immediately before ID token signing. Receives null
 * if the expected identity can no longer be resolved. Throw to invalidate the holder’s review.
 * @param mdocPaymentSigner Creates a fresh signer for the selected MSO device key, only for a payment proof.
 * @param requireCurrent Rechecks the holder's reviewed selection and advisories.
 */
class PresentationReviewGuard(
    private val mdocPaymentSigner: ((Crypto2Key) -> Signer)?,
    private val checkIdTokenSubject: (SelfIssuedIdTokenSubject?) -> Unit,
    private val requireCurrent: suspend () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    constructor(checkIdTokenSubject: (SelfIssuedIdTokenSubject?) -> Unit, requireCurrent: suspend () -> Unit) :
        this(null, checkIdTokenSubject, requireCurrent)

    /** For callers that check only the current selection and advisories. */
    constructor(requireCurrent: suspend () -> Unit) : this({}, requireCurrent)

    companion object Key : CoroutineContext.Key<PresentationReviewGuard>

    /** Recheck the review after a suspension that could have changed what the holder approved. */
    suspend fun check() { requireCurrent() }

    // Keep the provider's key intact. Only this detached device signature may use the payment operation.
    internal fun paymentKey(key: Crypto2Key): Crypto2Key {
        val signer = requireNotNull(mdocPaymentSigner) { "This review cannot authorize an mdoc payment" }(key)
        return object : Crypto2Key by key {
            override val capabilities = key.capabilities.copy(signer = signer, digestSigner = null)
        }
    }

    internal fun checkSubject(actual: SelfIssuedIdTokenSubject?) = checkIdTokenSubject(actual)
}

internal suspend fun requireCurrentPresentationReview() {
    currentCoroutineContext()[PresentationReviewGuard]?.check()
}
