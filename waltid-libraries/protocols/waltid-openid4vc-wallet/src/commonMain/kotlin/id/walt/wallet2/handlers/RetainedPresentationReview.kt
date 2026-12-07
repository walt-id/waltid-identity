package id.walt.wallet2.handlers

import id.walt.credentials.formats.SdJwtCredential
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.wallet2.consent.PreparedPaymentConsent
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.publicKeyThumbprint
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Wallet-issued disclosure review, bound to its selected credentials, holder, advisories and payment. */
class RetainedPresentationReview<R> internal constructor(
    val claims: PreparedPresentationReview,
    val status: WalletCredentialStatusSnapshot,
    val payment: PreparedPaymentConsent?,
    internal val owner: Wallet,
    internal val request: R,
    /** False only for an unambiguous disclosure covered by the same version of the selected registry entry. */
    val requiresAppReview: Boolean,
    internal val checkedInputs: suspend () -> PresentationInputs,
) {
    internal val token = Any()
    internal val guard = PresentationReviewGuard(checkIdTokenSubject = { actual ->
        if (actual != claims.idTokenSubject) throw PresentationReviewChangedException()
    }) { checkedInputs() }
}

/** The exact values used by one signing attempt, including the records that selected the holder keys. */
internal class PresentationInputs(
    val key: WalletKeyStoreEntry,
    val did: String?,
    val selected: CredentialSelection,
    val records: Map<String, StoredCredential>,
) {
    suspend fun review(authorization: AuthorizationRequest): PreparedPresentationReview {
        val crypto2 = key.crypto2Key
        val subject = if (crypto2 != null) {
            SelfIssuedIdTokenBuilder.resolveSubject(authorization, crypto2, did)
        } else {
            SelfIssuedIdTokenBuilder.resolveSubject(authorization, requireNotNull(key.legacyKey), did)
        }
        return preparePresentationReview(selected.matches, subject)
    }

    // Keep immutable comparisons across prompts. Do not retain live keys, stores or match objects.
    suspend fun retainedCheck(claims: PreparedPresentationReview): suspend (PresentationInputs) -> Unit {
        val thumbprint = key.publicKeyThumbprint()
        val holder = did
        val credentials = credentialIdentities()
        val metadata = selected.typeMetadataSnapshots.mapValues { it.value.toString() }
        return { actual ->
            if (actual.did != holder || actual.key.publicKeyThumbprint() != thumbprint ||
                actual.credentialIdentities() != credentials ||
                actual.selected.typeMetadataSnapshots.mapValues { it.value.toString() } != metadata ||
                preparePresentationReview(actual.selected.matches).credentials != claims.credentials
            ) throw PresentationReviewChangedException()
        }
    }

    private fun credentialIdentities() = records.mapValues { (_, record) ->
        val credential = record.credential
        val wire = (credential as? SdJwtCredential)?.signedWithDisclosures ?: credential.signed ?: credential.credentialData.toString()
        wire to record.holderKeyBinding
    }
}

internal suspend fun checkedPresentationInputs(
    load: suspend () -> PresentationInputs,
    check: suspend (PresentationInputs) -> Unit,
): PresentationInputs = try {
    load().also { check(it) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IllegalArgumentException) {
    currentCoroutineContext().ensureActive()
    throw PresentationReviewChangedException()
} catch (_: IllegalStateException) {
    currentCoroutineContext().ensureActive()
    throw PresentationReviewChangedException()
}

/** The selected credentials or holder changed while preparing to share. Review the current selection again. */
class PresentationReviewChangedException : IllegalStateException("Presentation changed. Review the updated selection before sharing.")
