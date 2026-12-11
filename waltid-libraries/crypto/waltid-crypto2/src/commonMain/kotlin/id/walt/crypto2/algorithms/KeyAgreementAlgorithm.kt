package id.walt.crypto2.algorithms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Operation used with a local private key and the peer’s public key to derive a shared secret. */
@Serializable
sealed interface KeyAgreementAlgorithm {

    /** Elliptic curve Diffie–Hellman on the curve of the EC key. */
    @Serializable
    @SerialName("ecdh")
    data object Ecdh : KeyAgreementAlgorithm

    /** X25519 or X448 agreement as selected by the key. See [RFC 7748](https://www.rfc-editor.org/rfc/rfc7748.html). */
    @Serializable
    @SerialName("xdh")
    data object Xdh : KeyAgreementAlgorithm

    /**
     * Provider-specific key agreement scheme.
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
    ) : KeyAgreementAlgorithm {
        init {
            require(id.isNotBlank()) { "Custom key-agreement algorithm ID cannot be blank" }
        }
    }

    /**
     * Key agreement scheme identified by a provider name and optional parameters.
     *
     * @constructor Use the identifier and parameters agreed with the provider.
     */
    @Serializable
    @SerialName("named")
    data class Named(
        /** Nonblank algorithm identifier, interpreted by the provider. */
        val id: String,
        /** Algorithm options in the provider’s vocabulary. Empty when no options are needed. */
        val parameters: Map<String, String> = emptyMap(),
    ) : KeyAgreementAlgorithm {
        init {
            require(id.isNotBlank()) { "Named key-agreement algorithm ID cannot be blank" }
        }
    }
}
