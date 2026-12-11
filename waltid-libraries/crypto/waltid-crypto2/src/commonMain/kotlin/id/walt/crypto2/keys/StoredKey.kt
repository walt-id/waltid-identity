@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.crypto2.keys

import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.Transient
import kotlin.jvm.JvmInline

/**
 * Identifier used to select a key provider. Keep it stable across restarts when persisting managed keys.
 *
 * @constructor Supply the identifier registered with the runtime.
 */
@Serializable
@JvmInline
value class ProviderId(
    /** Nonblank, case-sensitive provider identifier. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Provider ID cannot be blank" }
    }
}

/**
 * Identifier used to find a key in a store or provider. Its scope depends on the owner.
 *
 * @constructor Use the identifier assigned by the owner.
 */
@Serializable
@JvmInline
value class KeyId(
    /** Nonblank key identifier. Preserve its exact spelling. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Key ID cannot be blank" }
    }
}

/**
 * Encoded key bytes and their representation. Some encodings include private material. Protect them before
 * storage or transport.
 */
@Serializable
@JsonClassDiscriminator("format")
sealed interface EncodedKey {
    /** Encoded bytes. Treat as secret unless the key is known to contain only public material. */
    val data: BinaryData
    /** Format required to decode the bytes. */
    val encodingFormat: KeyEncodingFormat

    /**
     * JSON Web Key as defined by [RFC 7517](https://www.rfc-editor.org/rfc/rfc7517.html).
     *
     * @constructor Supply the encoded JWK and declare whether it contains secret material. Check untrusted input
     * before relying on the flag.
     */
    @Serializable
    @SerialName("jwk")
    data class Jwk(
        /** UTF-8 JSON bytes for one JWK. */
        override val data: BinaryData,
        /** Caller’s declaration that the JWK contains a private or symmetric key. */
        val privateMaterial: Boolean,
    ) : EncodedKey {
        /** Identifies the bytes as JSON Web Key. */
        @Transient
        override val encodingFormat = KeyEncodingFormat.JWK
    }

    /**
     * Public key in DER SubjectPublicKeyInfo format.
     *
     * @constructor Supply the DER bytes without PEM armor.
     */
    @Serializable
    @SerialName("spki-der")
    data class SpkiDer(
        /** DER-encoded public key and algorithm information. */
        override val data: BinaryData,
    ) : EncodedKey {
        /** Identifies the bytes as DER SubjectPublicKeyInfo. */
        @Transient
        override val encodingFormat = KeyEncodingFormat.SPKI_DER
    }

    /**
     * Private key in PKCS #8 DER format.
     *
     * @constructor Supply private DER bytes without PEM armor. Protect the encoded value as a secret.
     */
    @Serializable
    @SerialName("pkcs8-der")
    data class Pkcs8Der(
        /** DER-encoded private key information. */
        override val data: BinaryData,
    ) : EncodedKey {
        /** Identifies the bytes as DER PKCS #8. */
        @Transient
        override val encodingFormat = KeyEncodingFormat.PKCS8_DER
    }
}

/** Binary or JSON representation used for key import and export. */
enum class KeyEncodingFormat {
    /** JSON Web Key, public or private depending on its contents. */
    JWK,
    /** DER SubjectPublicKeyInfo containing a public key. */
    SPKI_DER,
    /** DER PKCS #8 containing private key information. */
    PKCS8_DER,
}

/**
 * Versioned restoration descriptor. It can contain a complete private key or require access to an external
 * provider. Store it encrypted and restore through a compatible runtime.
 */
@Serializable
@JsonClassDiscriminator("kind")
sealed interface StoredKey {
    /** Descriptor format version. Use `StoredKey.CURRENT_VERSION` for new records. */
    val version: Int
    /** Identifier the restored key should retain. */
    val id: KeyId
    /** Key family and parameters recorded at storage time. */
    val spec: KeySpec
    /** Intended key operations. Recheck support and access when restoring. */
    val usages: Set<KeyUsage>
    /** Optional string metadata preserved with this descriptor. Treat it as sensitive. */
    val metadata: Map<String, String>

    /**
     * Software key stored with its encoded material. A copy can carry signing authority.
     *
     * @constructor Use the current descriptor version and the original key specification and usages.
     */
    @Serializable
    @SerialName("software")
    data class Software(
        /** Descriptor format version. Use `StoredKey.CURRENT_VERSION` for new records. */
        override val version: Int,
        /** Identifier the restored key should retain. */
        override val id: KeyId,
        /** Key family and parameters recorded at storage time. */
        override val spec: KeySpec,
        /** Intended key operations. Recheck support and access when restoring. */
        override val usages: Set<KeyUsage>,
        /** Encoded key. Private or symmetric material must remain secret. */
        val material: EncodedKey,
        /** Optional string metadata preserved with this descriptor. Treat it as sensitive. */
        override val metadata: Map<String, String> = emptyMap(),
    ) : StoredKey {
        init {
            require(version == CURRENT_VERSION) { "Unsupported software key version: $version" }
        }
    }

    /**
     * Reference to a key held by a provider. Copying this descriptor alone may leave the key inaccessible on another
     * installation.
     *
     * @constructor Use the current descriptor version. Preserve the provider schema and opaque data together. Any
     * cached public key must contain only public material.
     */
    @Serializable
    @SerialName("managed")
    data class Managed(
        /** Descriptor format version. Use `StoredKey.CURRENT_VERSION` for new records. */
        override val version: Int,
        /** Identifier the restored key should retain. */
        override val id: KeyId,
        /** Key family and parameters recorded at storage time. */
        override val spec: KeySpec,
        /** Intended key operations. Recheck support and access when restoring. */
        override val usages: Set<KeyUsage>,
        /** Identifier used to find the provider at restore time. */
        val provider: ProviderId,
        /** Positive version of the provider’s own restoration format. */
        val providerSchemaVersion: Int,
        /** Provider-specific restoration bytes. Preserve them exactly and restrict access. */
        val providerData: BinaryData,
        /** Optional public representation. Null when the descriptor carries no public copy. */
        val publicKey: EncodedKey? = null,
        /** Optional string metadata preserved with this descriptor. Treat it as sensitive. */
        override val metadata: Map<String, String> = emptyMap(),
    ) : StoredKey {
        init {
            require(version == CURRENT_VERSION) { "Unsupported managed key version: $version" }
            require(providerSchemaVersion > 0) { "Provider schema version must be positive" }
            require(publicKey !is EncodedKey.Pkcs8Der) { "Managed public key cannot contain PKCS8 private material" }
            (publicKey as? EncodedKey.Jwk)?.requirePublicJwk(spec)
        }
    }

    /** Format information shared by the software and managed descriptors. */
    companion object {
        /** Only descriptor version accepted by these constructors. Provider data has its own version. */
        const val CURRENT_VERSION = 1
    }
}
