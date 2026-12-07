@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.crypto2.algorithms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Signature scheme and wire encoding for a signing or verification operation. Both peers must use matching
 * parameters.
 */
@Serializable
@JsonClassDiscriminator("type")
sealed interface SignatureAlgorithm {

    /**
     * ECDSA over the key’s curve.
     *
     * @constructor Select the digest and the signature representation required by the protocol.
     */
    @Serializable
    @SerialName("ecdsa")
    data class Ecdsa(
        /** Hash of the message used for ECDSA. */
        val digest: DigestAlgorithm,
        /** Encoding of the signature components. Defaults to fixed-width IEEE P1363. */
        val encoding: EcdsaSignatureEncoding = EcdsaSignatureEncoding.IEEE_P1363,
    ) : SignatureAlgorithm

    /**
     * Edwards-curve signature using the curve of the key. See [RFC
     * 8032](https://www.rfc-editor.org/rfc/rfc8032.html).
     */
    @Serializable
    @SerialName("eddsa")
    data object EdDsa : SignatureAlgorithm

    /**
     * RSASSA-PKCS1-v1_5 signature. See [RFC 8017 §8.2](https://www.rfc-editor.org/rfc/rfc8017.html#section-8.2).
     *
     * @constructor Select the message digest required by the peer.
     */
    @Serializable
    @SerialName("rsa-pkcs1")
    data class RsaPkcs1(
        /** Message digest used in the encoded signature input. */
        val digest: DigestAlgorithm,
    ) : SignatureAlgorithm

    /**
     * RSASSA-PSS signature. See [RFC 8017 §8.1](https://www.rfc-editor.org/rfc/rfc8017.html#section-8.1).
     *
     * @constructor Match the peer’s digest, mask generation and salt policy. Providers can restrict these
     * combinations.
     */
    @Serializable
    @SerialName("rsa-pss")
    data class RsaPss(
        /** Digest applied to the message. */
        val digest: DigestAlgorithm,
        /** Digest for the mask generation function. Defaults to the selected digest. */
        val mgfDigest: DigestAlgorithm = digest,
        /** Nonnegative salt length in bytes. Null delegates the length to the provider. */
        val saltLengthBytes: Int? = null,
    ) : SignatureAlgorithm {
        init {
            require(saltLengthBytes == null || saltLengthBytes >= 0) { "RSA-PSS salt length cannot be negative" }
        }
    }

    /**
     * Provider-specific signature scheme.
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
    ) : SignatureAlgorithm {
        init {
            require(id.isNotBlank()) { "Custom signature algorithm ID cannot be blank" }
        }
    }
}

/** Representation of the ECDSA signature pair (r, s). */
@Serializable
enum class EcdsaSignatureEncoding {
    /** Unsigned r followed by unsigned s, each padded to the curve width. JOSE uses this form. */
    IEEE_P1363,
    /** ASN.1 DER sequence of two INTEGER values. */
    DER,
}
