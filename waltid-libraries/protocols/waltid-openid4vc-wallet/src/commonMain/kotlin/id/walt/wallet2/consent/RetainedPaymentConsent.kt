package id.walt.wallet2.consent

import dev.whyoleg.cryptography.random.CryptographyRandom
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.Signer
import id.walt.crypto2.keys.toPublicJwk
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.transactiondata.decodeList
import id.walt.verifier.openid.transactiondata.singleAuthorizer
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.handlers.PresentationCredentialSelection
import id.walt.wallet2.handlers.PresentationDisclosureSelection
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json

/**
 * Issuer trust, display languages and signing policy for stateful payment review.
 *
 * @constructor Enable mdoc payments only by supplying a signer that requires fresh biometric
 * approval for the selected key. The mdoc response binds the transaction without a KB-JWT.
 * Leave the signer null for SD-JWT payments only.
 */
class PaymentConsentPolicy(
    /** Authenticates the selected SD-JWT credential and resolves issuer instructions. */
    val resolver: PaymentConsentResolver,
    preferredLocales: List<String>,
    internal val mdocPaymentSigner: ((Key) -> Signer)?,
) {
    /** Review SD-JWT payments using these languages in preference order. */
    constructor(resolver: PaymentConsentResolver, preferredLocales: List<String>) : this(resolver, preferredLocales, null)

    /** Ordered language preferences captured at configuration time. */
    val preferredLocales: List<String> = preferredLocales.toList()
}

/** One immutable review. Display the payment and applicable warnings before asking for approval. */
class PreparedPaymentConsent internal constructor(
    /** Return this opaque value only for the exact review the holder approved. */
    val revision: String,
    /** Authenticated instructions and values to show together. */
    val payment: PaymentConsent,
    /** Wallet-owned warning must remain visible even when the issuer supplies no security hint. */
    val requiresUnsignedRequestWarning: Boolean,
)

/** Accessed only under the owning preview session's exclusive lease. */
internal class RetainedPaymentConsent {
    private var prepared: Pair<PaymentConsentBinding, PreparedPaymentConsent>? = null

    suspend fun prepare(
        request: AuthorizationRequest,
        selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        credentials: List<PresentationCredentialSelection>,
        disclosures: List<PresentationDisclosureSelection>?,
        key: WalletKeyStoreEntry,
        policy: PaymentConsentPolicy,
        holderDid: String? = null,
        requiresUnsignedRequestWarning: Boolean = false,
        typeMetadataSnapshots: Map<String, JsonObject>,
    ): PreparedPaymentConsent? {
        prepared = null // Failed re-preparation cannot leave an older acknowledgment available.
        val payment = selectedPayment(request, selection, typeMetadataSnapshots) ?: return null
        val binding = binding(request, selection, credentials, disclosures, key, policy, holderDid)
        val consent = policy.resolver.resolve(payment.credential, payment.payload, policy.preferredLocales, payment.snapshot)
        return PreparedPaymentConsent(CryptographyRandom.nextBytes(32).encodeToBase64Url(), consent, requiresUnsignedRequestWarning).also {
            prepared = binding to it
        }
    }

    suspend fun confirm(
        revision: String?,
        request: AuthorizationRequest,
        selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        credentials: List<PresentationCredentialSelection>,
        disclosures: List<PresentationDisclosureSelection>?,
        key: WalletKeyStoreEntry,
        policy: PaymentConsentPolicy,
        holderDid: String? = null,
        consume: Boolean = true,
    ): PaymentConsent? {
        if (selectedPayment(request, selection) == null) return null
        val snapshot = prepared
        if (consume) prepared = null
        if (revision == null || snapshot == null) consentFailure(PaymentConsentFailure.CONSENT_REQUIRED)
        if (revision != snapshot.second.revision || snapshot.first != binding(request, selection, credentials, disclosures, key, policy, holderDid)) {
            consentFailure(PaymentConsentFailure.STALE_CONSENT)
        }
        return snapshot.second.payment
    }
}

private data class SelectedPayment(val credential: SdJwtCredential, val payload: JsonObject, val snapshot: JsonObject?)

private fun selectedPayment(
    request: AuthorizationRequest,
    selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    typeMetadataSnapshots: Map<String, JsonObject> = emptyMap(),
): SelectedPayment? {
    val payments = decodeList(request.transactionData.orEmpty()).filter { it.transactionData.type == TS12_PAYMENT_TYPE }
    if (payments.isEmpty()) return null
    val payment = payments.singleOrNull() ?: consentFailure(PaymentConsentFailure.UNSUPPORTED_PAYMENT)
    val match = payment.singleAuthorizer(selection) { consentFailure(PaymentConsentFailure.UNSUPPORTED_PAYMENT) }
    val authorizer = match.credential as RawDcqlCredential
    // The retained review checks mdoc opt-in. Only SD-JWT uses issuer display metadata.
    val credential = authorizer.originalCredential as? SdJwtCredential ?: return null
    if (payment.details.keys != setOf("payload")) consentFailure(PaymentConsentFailure.UNSUPPORTED_PAYMENT)
    return SelectedPayment(credential,
        payment.details["payload"] as? JsonObject ?: consentFailure(PaymentConsentFailure.INVALID_PAYMENT),
        typeMetadataSnapshots[authorizer.id])
}

private data class PaymentConsentBinding(
    val requestJson: String,
    val credentials: List<PresentationCredentialSelection>,
    val disclosures: List<PresentationDisclosureSelection>?,
    val credentialWires: Map<String, String>,
    val credentialData: Map<String, String>,
    val holderDid: String?,
    val keyId: String,
    val keyThumbprint: String,
    val locales: List<String>,
)

private suspend fun binding(
    request: AuthorizationRequest,
    selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    credentials: List<PresentationCredentialSelection>,
    disclosures: List<PresentationDisclosureSelection>?,
    key: WalletKeyStoreEntry,
    policy: PaymentConsentPolicy,
    holderDid: String?,
): PaymentConsentBinding {
    val selected = selection.values.flatten().associate { match ->
        val raw = match.credential as RawDcqlCredential
        raw.id to (raw.originalCredential as DigitalCredential)
    }
    val holder = key.crypto2Key ?: consentFailure(PaymentConsentFailure.STALE_CONSENT)
    val publicKey = holder.capabilities.publicKeyExporter?.exportPublicKey()?.toPublicJwk(holder.spec)
        ?: consentFailure(PaymentConsentFailure.STALE_CONSENT)
    return PaymentConsentBinding(
        Json.encodeToString(AuthorizationRequest.serializer(), request),
        credentials.sortedWith(compareBy({ it.queryId }, { it.credentialId })).toList(),
        disclosures?.sortedWith(compareBy({ it.queryId }, { it.credentialId }, { it.path }))?.toList(),
        selected.mapValues { (_, credential) -> (credential as? SdJwtCredential)?.signedWithDisclosures ?: credential.signed.orEmpty() },
        selected.mapValues { it.value.credentialData.toString() },
        holderDid, key.keyId, Jwk.sha256Thumbprint(publicKey), policy.preferredLocales.toList(),
    )
}
