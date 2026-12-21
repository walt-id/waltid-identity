package id.walt.wallet2.mobile

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.wallet2.persistence.keys.*

/** Real software signatures with synthetic native facts. Tracks which signing route the wallet used. */
internal class SyntheticPaymentProvider private constructor(
    val key: ManagedKey,
    private val nativeSigner: Signer,
) : PlatformManagedKeyProvider {
    var policy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet
    var facts = eligibleFacts()
    var inspections = 0
    var freshSupported = false
    var freshFailure: Throwable? = null
    var freshAuthorizations = 0
    var freshSignatures = 0
    var signatures = 0
    var signingFailure: Throwable? = null
    var freshKey: StoredKey.Managed? = null
    override suspend fun <T> withFreshBiometricAuthorization(stored: StoredKey.Managed, operation: suspend (Signer) -> T): T {
        freshKey = stored
        freshAuthorizations++
        if (!freshSupported) return super.withFreshBiometricAuthorization(stored, operation)
        freshFailure?.let { throw it }
        return operation(Signer { data, algorithm -> freshSignatures++; nativeSigner.sign(data, algorithm) })
    }
    override fun keyUseAuthorizationPolicy(stored: StoredKey.Managed) = policy
    override suspend fun keyFacts(stored: StoredKey.Managed): PlatformKeyFacts { inspections++; return facts }
    override suspend fun preflight(requirements: WalletKeyRequirements): KeyUseAuthorizationSupport = error("Not used")
    override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey = error("Not used")
    override suspend fun restoreManagedKey(stored: StoredKey.Managed): PlatformManagedKeyRestoration = error("Not used")
    override suspend fun deleteManagedKey(stored: StoredKey.Managed) = error("Not used")

    companion object {
        suspend fun create(): SyntheticPaymentProvider {
            val software = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("synthetic-native-holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
            )
            val descriptor = StoredKey.Managed(
                StoredKey.CURRENT_VERSION, software.id, software.spec, software.usages,
                ProviderId("synthetic-platform"), 1, BinaryData(byteArrayOf(1)),
                requireNotNull(software.capabilities.publicKeyExporter).exportPublicKey(),
            )
            val native = requireNotNull(software.capabilities.signer)
            lateinit var provider: SyntheticPaymentProvider
            val key = object : ManagedKey {
                override val storedKey = descriptor
                override val capabilities = software.capabilities.copy(
                    privateKeyExporter = null,
                    signer = Signer { data, algorithm ->
                        provider.signatures++
                        provider.signingFailure?.let { throw it }
                        native.sign(data, algorithm)
                    },
                )
            }
            provider = SyntheticPaymentProvider(key, native)
            return provider
        }

        fun eligibleFacts() = PlatformKeyFacts(
            origin = KeyOrigin.GENERATED, securityLevel = KeySecurityLevel.SECURE_ENCLAVE,
            protection = KeyProtectionLevel.HARDWARE, authorizationEvidence = KeyAuthorizationEvidence.CREATION_RECORD,
        )
    }
}
