package id.walt.wallet2.mobile.presentation

import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.*
import id.walt.wallet2.history.*
import id.walt.wallet2.handlers.WalletScaPresentationAuthorizer
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.waltid.openid4vp.wallet.presentation.ScaAuthenticationMethods
import id.waltid.openid4vp.wallet.presentation.ScaPresentation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Binds payment evidence to native signing, using a fresh single-use authorization for timed keys. */
internal class NativeScaPresentationAuthorizer(
    private val provider: PlatformManagedKeyProvider,
    private val audit: WalletHistoryWriter? = null,
) : WalletScaPresentationAuthorizer {
    override suspend fun authorize(key: Key, presentation: ScaPresentation): ScaAuthenticationMethods {
        checkBinding(key, presentation)
        requireProtection(key, allowTimed = false)
        return methods
    }

    override suspend fun withAuthorizedSigner(
        key: Key,
        presentation: ScaPresentation,
        operation: suspend (ScaAuthenticationMethods, Signer) -> String,
    ): String {
        checkBinding(key, presentation)
        return withPaymentSigner(key) { operation(methods, it) }
    }

    private suspend fun checkBinding(key: Key, presentation: ScaPresentation) {
        if (key.id.value != presentation.holderKeyId || presentation.signingAlgorithm != "ES256") {
            unavailable("the selected proof key is not eligible")
        }
    }

    // An mdoc signs the ordinary COSE DeviceAuthentication. No JWT authentication claims are generated.
    fun mdocPaymentSigner(key: Key): Signer = Signer { data, algorithm ->
        if (algorithm !is SignatureAlgorithm.Ecdsa || algorithm.digest != DigestAlgorithm.SHA_256) {
            unavailable("the device signature must use P-256 with SHA-256")
        }
        withPaymentSigner(key) { it.sign(data, algorithm) }
    }

    private suspend fun <T> withPaymentSigner(key: Key, operation: suspend (Signer) -> T): T {
        suspend fun sign(signer: Signer): T {
            currentCoroutineContext().ensureActive()
            return operation(signer).also { currentCoroutineContext().ensureActive() }
        }
        val (managed, policy) = requireProtection(key, allowTimed = true)
        return if (policy is KeyUseAuthorizationPolicy.BiometricTimedReuse) {
            provider.withFreshBiometricAuthorization(managed.storedKey, ::sign)
        } else sign(requireNotNull(key.capabilities.signer))
    }

    private suspend fun requireProtection(key: Key, allowTimed: Boolean): Pair<ManagedKey, KeyUseAuthorizationPolicy> {
        val managed = key as? ManagedKey ?: unavailable("a platform-managed signing key is required")
        if (key.spec != KeySpec.Ec(EcCurve.P256) || KeyUsage.SIGN !in key.usages ||
            key.capabilities.signer == null || key.capabilities.privateKeyExporter != null
        ) unavailable("the selected proof key is not eligible")

        val stored = managed.storedKey
        val policy = provider.keyUseAuthorizationPolicy(stored)
        if (policy != KeyUseAuthorizationPolicy.BiometricCurrentSet &&
            !(allowTimed && policy is KeyUseAuthorizationPolicy.BiometricTimedReuse)) {
            unavailable("biometric-only authentication bound to this payment is required")
        }
        // This restores and validates the actual native entry. Persisted policy alone is not evidence.
        val facts = provider.keyFacts(stored)
        if (facts.origin != KeyOrigin.GENERATED || facts.protection != KeyProtectionLevel.HARDWARE ||
            facts.securityLevel !in setOf(KeySecurityLevel.TRUSTED_ENVIRONMENT, KeySecurityLevel.STRONGBOX, KeySecurityLevel.SECURE_ENCLAVE) ||
            facts.authorizationEvidence !in setOf(KeyAuthorizationEvidence.NATIVE_ATTRIBUTES, KeyAuthorizationEvidence.CREATION_RECORD)
        ) unavailable("native key protection and authorization provenance could not be established")

        return managed to policy
    }

    // SD-JWT only. The provider cannot attest the modality or a specific certified WSCD category.
    private val methods = ScaAuthenticationMethods.PossessionAndInherence(
        possession = ScaAuthenticationMethods.Possession.OTHER,
        inherence = ScaAuthenticationMethods.Inherence.OTHER,
    )

    private suspend fun unavailable(reason: String): Nothing {
        audit?.record(WalletHistoryEvent(type = "SecurityException", facts = HistoryFacts(
            HistoryOutcome.Failed, HistoryReason.AuthenticationRejected, operation = "Payment authentication")))
        throw KeyUseAuthorizationException(
            KeyUseAuthorizationFailure.UnsupportedCombination,
            "TS12 authentication evidence is unavailable: $reason",
        )
    }
}
