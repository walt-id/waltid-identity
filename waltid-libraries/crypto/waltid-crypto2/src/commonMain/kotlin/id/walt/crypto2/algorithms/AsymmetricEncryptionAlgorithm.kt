@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.crypto2.algorithms

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/** Public-key encryption scheme. Decryption requires the matching parameters and recipient key. */
@Serializable
@JsonClassDiscriminator("type")
sealed interface AsymmetricEncryptionAlgorithm {

    /**
     * RSAES-OAEP encryption. See [RFC 8017 §7.1](https://www.rfc-editor.org/rfc/rfc8017.html#section-7.1).
     *
     * @constructor Specify both hashes if the peer uses a different mask generation digest.
     */
    @Serializable
    @SerialName("rsa-oaep")
    data class RsaOaep(
        /** Hash used by OAEP. */
        val digest: DigestAlgorithm,
        /** Digest for the mask generation function. Defaults to the selected digest. */
        val mgfDigest: DigestAlgorithm = digest,
    ) : AsymmetricEncryptionAlgorithm

    /**
     * Legacy RSAES-PKCS1-v1_5 encryption. Prefer OAEP for new protocols. See [RFC 8017
     * §7](https://www.rfc-editor.org/rfc/rfc8017.html#section-7).
     */
    @Serializable
    @SerialName("rsa-pkcs1")
    data object RsaPkcs1 : AsymmetricEncryptionAlgorithm

    /**
     * Provider-specific public-key encryption scheme.
     *
     * @constructor Use the identifier and parameters agreed with the provider.
     */
    @Serializable
    @SerialName("custom")
    data class Custom(
        /** Nonblank algorithm identifier, interpreted by the provider. */
        val id: String,
        /** Algorithm options in the provider’s vocabulary. Empty when no options are needed. */
        val parameters: Map<String, String> = emptyMap(),
    ) : AsymmetricEncryptionAlgorithm {
        init {
            require(id.isNotBlank()) { "Custom encryption algorithm ID cannot be blank" }
        }
    }
}
