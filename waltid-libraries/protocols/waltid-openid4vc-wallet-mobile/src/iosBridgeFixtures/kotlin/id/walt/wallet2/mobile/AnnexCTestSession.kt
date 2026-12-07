package id.walt.wallet2.mobile

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.mdoc.objects.deviceretrieval.DeviceRequest
import id.walt.wallet2.mobile.swiftinterop.WalletBridgeConfiguration
import id.walt.wallet2.mobile.swiftinterop.toWalletConfiguration
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore

/** Synthetic mDL bound to an in-memory holder key for native Annex C consent tests. */
public class AnnexCTestSession {
    /** A signed request for the given name, bound to https://verifier.example. */
    public val signedRequest: String = SIGNED_READER_REQUEST

    /** The same request with reader authentication omitted. */
    public val anonymousRequest: String = DeviceRequest.decodeFromBase64Url(signedRequest).let { request ->
        request.copy(docRequests = request.docRequests.map { it.copy(readerAuth = null) }).encodeToBase64Url()
    }

    /** HPKE recipient bound to the signed transcript. */
    public val encryptionInfo: String = READER_ENCRYPTION_INFO

    /** Pass the Swift wallet configuration through the ordinary bridge policy conversion. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    public suspend fun openWallet(configuration: WalletBridgeConfiguration): Wallet {
        val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("annex-bridge-holder"),
                spec = KeySpec.Edwards(EdwardsCurve.ED25519),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val keys = InMemoryPolicyAwareWalletKeyStore().also { it.addCrypto2Key(key) }
        val credentials = InMemoryCredentialStore().also { it.addCredential(annexCBoundMdl(key, keys)) }
        return Wallet(
            walletId = configuration.walletId,
            keyStore = keys,
            didStore = InMemoryDidStore(),
            credentialStore = credentials,
            annexCReaderPolicy = configuration.toWalletConfiguration().digitalCredentials.annexCReaderPolicy,
        )
    }
}
