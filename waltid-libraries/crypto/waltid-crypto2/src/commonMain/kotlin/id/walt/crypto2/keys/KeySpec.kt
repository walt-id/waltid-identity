@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.crypto2.keys

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlin.jvm.JvmInline

/** Key family and parameters. Check provider support for the requested specification and usages before generation. */
@Serializable
@JsonClassDiscriminator("type")
sealed interface KeySpec {

    /**
     * Elliptic curve key on a named Weierstrass curve.
     *
     * @constructor Choose the curve used by both peers.
     */
    @Serializable
    @SerialName("ec")
    data class Ec(
        /** Named curve, such as P-256. */
        val curve: EcCurve,
    ) : KeySpec

    /**
     * Edwards curve key, typically used for Edwards-curve signatures.
     *
     * @constructor Choose the signature curve.
     */
    @Serializable
    @SerialName("edwards")
    data class Edwards(
        /** Edwards curve name. */
        val curve: EdwardsCurve,
    ) : KeySpec

    /**
     * Montgomery curve key for agreement.
     *
     * @constructor Choose the agreement curve.
     */
    @Serializable
    @SerialName("montgomery")
    data class Montgomery(
        /** Montgomery curve name. */
        val curve: MontgomeryCurve,
    ) : KeySpec

    /**
     * RSA public or private key specification.
     *
     * @constructor Supply a positive modulus length. A provider may restrict the allowed sizes.
     */
    @Serializable
    @SerialName("rsa")
    data class Rsa(
        /** Modulus length in bits. */
        val bits: Int,
    ) : KeySpec {
        init {
            require(bits > 0) { "RSA key size must be positive" }
        }
    }

    /**
     * Shared secret key specification.
     *
     * @constructor Supply the family and a positive size supported by the provider.
     */
    @Serializable
    @SerialName("symmetric")
    data class Symmetric(
        /** Algorithm family for the secret key. */
        val family: SymmetricKeyType,
        /** Secret key length in bits. */
        val bits: Int,
    ) : KeySpec {
        init {
            require(bits > 0) { "Symmetric key size must be positive" }
        }
    }

    /**
     * Provider-specific key specification.
     *
     * @constructor Agree on the family and parameter vocabulary with the provider.
     */
    @Serializable
    @SerialName("custom")
    data class Custom(
        /** Nonblank provider-defined key family. */
        val family: String,
        /** Provider-defined settings. Empty when no parameters are needed. */
        val parameters: Map<String, String> = emptyMap(),
    ) : KeySpec {
        init {
            require(family.isNotBlank()) { "Custom key family cannot be blank" }
        }
    }
}

/**
 * Name of a Weierstrass curve.
 *
 * @constructor Use a predefined name or one understood by the provider.
 */
@Serializable
@JvmInline
value class EcCurve(
    /** Exact Weierstrass curve name passed to the provider. */
    val name: String,
) {
    /** Common Weierstrass curve names. Availability depends on the provider. */
    companion object {
        /** NIST P-256 curve identifier. */
        val P256 = EcCurve("P-256")
        /** NIST P-384 curve identifier. */
        val P384 = EcCurve("P-384")
        /** NIST P-521 curve identifier. */
        val P521 = EcCurve("P-521")
        /** SECG secp256k1 curve identifier. */
        val SECP256K1 = EcCurve("secp256k1")
        /** Brainpool P256r1 curve identifier. */
        val BRAINPOOL_P256R1 = EcCurve("brainpoolP256r1")
        /** Brainpool P384r1 curve identifier. */
        val BRAINPOOL_P384R1 = EcCurve("brainpoolP384r1")
        /** Brainpool P512r1 curve identifier. */
        val BRAINPOOL_P512R1 = EcCurve("brainpoolP512r1")
    }
}

/**
 * Name of a Edwards signature curve.
 *
 * @constructor Use a predefined name or one understood by the provider.
 */
@Serializable
@JvmInline
value class EdwardsCurve(
    /** Exact Edwards signature curve name passed to the provider. */
    val name: String,
) {
    /** Common Edwards signature curve names. Availability depends on the provider. */
    companion object {
        /** Ed25519 curve identifier. */
        val ED25519 = EdwardsCurve("Ed25519")
        /** Ed448 curve identifier. */
        val ED448 = EdwardsCurve("Ed448")
    }
}

/**
 * Name of a Montgomery agreement curve.
 *
 * @constructor Use a predefined name or one understood by the provider.
 */
@Serializable
@JvmInline
value class MontgomeryCurve(
    /** Exact Montgomery agreement curve name passed to the provider. */
    val name: String,
) {
    /** Common Montgomery agreement curve names. Availability depends on the provider. */
    companion object {
        /** X25519 curve identifier. */
        val X25519 = MontgomeryCurve("X25519")
        /** X448 curve identifier. */
        val X448 = MontgomeryCurve("X448")
    }
}

/**
 * Name of a symmetric key family.
 *
 * @constructor Use a predefined name or one understood by the provider.
 */
@Serializable
@JvmInline
value class SymmetricKeyType(
    /** Exact symmetric key family name passed to the provider. */
    val name: String,
) {
    /** Common symmetric key family names. Availability depends on the provider. */
    companion object {
        /** AES encryption key family. */
        val AES = SymmetricKeyType("AES")
        /** HMAC message authentication key family. */
        val HMAC = SymmetricKeyType("HMAC")
        /** ChaCha20 encryption key family. */
        val CHACHA20 = SymmetricKeyType("ChaCha20")
    }
}

/** Intended operations on the key. The provider and key policy can further limit individual operations. */
@Serializable
enum class KeyUsage {
    /** Create signatures. */
    SIGN,
    /** Verify signatures. */
    VERIFY,
    /** Encrypt plaintext. */
    ENCRYPT,
    /** Recover plaintext from ciphertext. */
    DECRYPT,
    /** Derive a shared secret with a peer. */
    KEY_AGREEMENT,
    /** Protect another key for storage or transfer. */
    WRAP,
    /** Recover a wrapped key. */
    UNWRAP,
}
