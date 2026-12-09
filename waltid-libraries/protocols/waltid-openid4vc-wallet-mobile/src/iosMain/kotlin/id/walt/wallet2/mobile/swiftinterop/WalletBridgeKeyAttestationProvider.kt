package id.walt.wallet2.mobile.swiftinterop

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toStoredSoftwareKey
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.handlers.KeyAttestationRequest
import id.walt.wallet2.mobile.issuance.KeyAttestationDecision

/**
 * Public proof key and issuer requirements supplied to a Swift wallet provider.
 * @property credentialIssuer Credential issuer requesting the proof.
 * @property proofKeyJwk Selected proof key encoded as a public JWK JSON object.
 * @property nonce Current issuer nonce, when supplied.
 * @property requiredKeyStorage Accepted storage values, or null when unconstrained.
 * @property requiredUserAuthentication Accepted authentication values, or null when unconstrained.
 */
public data class WalletBridgeKeyAttestationRequest(
    public val credentialIssuer: String,
    public val proofKeyJwk: String,
    public val nonce: String?,
    public val requiredKeyStorage: List<String>?,
    public val requiredUserAuthentication: List<String>?,
)

/** Runtime provider; trust in this provider's assertions is established by the application. */
public interface WalletBridgeKeyAttestationProvider {
    /** Independently obtained public JWK used to verify the provider's signed attestations. */
    public val verificationPublicJwk: String

    /** Returns a signed key-attestation JWT for this key, nonce and set of requirements. */
    public suspend fun attest(request: WalletBridgeKeyAttestationRequest): String
}

/** Selects an immutable provider and its verification key for the issuer requiring attestation. */
public interface WalletBridgeKeyAttestationProviderResolver {
    /** Distinguishes an explicit refusal from delegation to the wallet's configured provider. */
    public suspend fun resolve(credentialIssuer: String): WalletBridgeKeyAttestation
}

/** Swift proof-key decision, converted only when the selected credential needs attestation. */
public sealed class WalletBridgeKeyAttestation {
    /** Use the native attester. */
    public class Custom(
        /** Trusted native provider for this issuer. */
        public val provider: WalletBridgeKeyAttestationProvider,
    ) : WalletBridgeKeyAttestation()

    /** Use the wallet's key-capable service. */
    public data object WalletProvider : WalletBridgeKeyAttestation()

    /** Reject this issuer's attestation request. */
    public data object Reject : WalletBridgeKeyAttestation()
}

internal suspend fun WalletBridgeKeyAttestation.toKeyAttestation(): KeyAttestationDecision = when (this) {
    is WalletBridgeKeyAttestation.Custom -> KeyAttestationDecision.Custom(provider.toKeyAttestationProvider())
    WalletBridgeKeyAttestation.WalletProvider -> KeyAttestationDecision.WalletProvider
    WalletBridgeKeyAttestation.Reject -> KeyAttestationDecision.Reject
}

internal suspend fun WalletBridgeKeyAttestationProvider.toKeyAttestationProvider(): KeyAttestationProvider {
    val provider = this
    val publicKey = EncodedKey.Jwk(BinaryData(verificationPublicJwk.encodeToByteArray()), false)
    val key = CryptoRuntime(defaultSoftwareKeyProviders()).restore(
        publicKey.toStoredSoftwareKey(KeyId("wallet-key-attester"), setOf(KeyUsage.VERIFY)),
    )
    return object : KeyAttestationProvider {
        override val verificationKey = key

        override suspend fun attest(request: KeyAttestationRequest): String = provider.attest(
            WalletBridgeKeyAttestationRequest(
                request.credentialIssuer,
                request.proofKey.data.toByteArray().decodeToString(),
                request.nonce,
                request.requirements.keyStorage?.toList(),
                request.requirements.userAuthentication?.toList(),
            ),
        )
    }
}
