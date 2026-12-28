package id.waltid.openid4vp.wallet.presentation

import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.Signer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant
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

    internal fun withAdditionalCheck(check: suspend () -> Unit) =
        PresentationReviewGuard(mdocPaymentSigner, checkIdTokenSubject) {
            requireCurrent()
            check()
        }
}

internal suspend fun requireCurrentPresentationReview() {
    currentCoroutineContext()[PresentationReviewGuard]?.check()
}

internal class RegistrationDeadline(val expiresAt: Instant?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RegistrationDeadline>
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
    val checkRegistration: suspend () -> Unit = {
        requireCurrentRegistration(expiresAt, clock.now())
        recheckStatus?.let { check ->
            check()
            requireCurrentRegistration(expiresAt, clock.now())
        }
    }
    val guard = hostGuard?.withAdditionalCheck(checkRegistration) ?: PresentationReviewGuard(checkRegistration)
    val deadline = listOfNotNull(expiresAt, currentCoroutineContext()[RegistrationDeadline]?.expiresAt).minOrNull()
    return withContext(guard + RegistrationDeadline(deadline)) {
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
