package id.walt.crypto2.algorithms

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Hash function identified by name. A provider may support only a subset of the predefined names.
 *
 * @constructor Use a predefined identifier or a name supported by the chosen provider.
 */
@Serializable
@JvmInline
value class DigestAlgorithm(
    /** Nonblank algorithm name. Equality compares the exact spelling. */
    val name: String,
) {
    init {
        require(name.isNotBlank()) { "Digest algorithm name cannot be blank" }
    }

    /** Predefined digest identifiers, including legacy algorithms used to read existing data. */
    companion object {
        /** SHA-1 produces 20 bytes. For legacy data only. Do not use for new signatures. */
        val SHA_1 = DigestAlgorithm("SHA-1")
        /** SHA-224 produces 28 bytes. */
        val SHA_224 = DigestAlgorithm("SHA-224")
        /** SHA-256 produces 32 bytes. */
        val SHA_256 = DigestAlgorithm("SHA-256")
        /** SHA-384 produces 48 bytes. */
        val SHA_384 = DigestAlgorithm("SHA-384")
        /** SHA-512 produces 64 bytes. */
        val SHA_512 = DigestAlgorithm("SHA-512")

        /** SHA3-224 produces 28 bytes. */
        val SHA3_224 = DigestAlgorithm("SHA3-224")
        /** SHA3-256 produces 32 bytes. */
        val SHA3_256 = DigestAlgorithm("SHA3-256")
        /** SHA3-384 produces 48 bytes. */
        val SHA3_384 = DigestAlgorithm("SHA3-384")
        /** SHA3-512 produces 64 bytes. */
        val SHA3_512 = DigestAlgorithm("SHA3-512")

        /** MD5 produces 16 bytes. For legacy data only. Do not use for new signatures. */
        val MD5 = DigestAlgorithm("MD5")
        /** RIPEMD-160 produces 20 bytes. */
        val RIPEMD_160 = DigestAlgorithm("RIPEMD-160")

        /** Predefined names. This list includes legacy digests and omits provider-specific names. */
        val entries = listOf(
            SHA_1, SHA_224, SHA_256, SHA_384, SHA_512,
            SHA3_224, SHA3_256, SHA3_384, SHA3_512,
            MD5, RIPEMD_160,
        )
    }

}

/** Expected digest length in bytes, or null when the name has no built-in length. */
val DigestAlgorithm.outputSizeBytes: Int?
    get() = when (this) {
        DigestAlgorithm.MD5 -> 16
        DigestAlgorithm.SHA_1, DigestAlgorithm.RIPEMD_160 -> 20
        DigestAlgorithm.SHA_224, DigestAlgorithm.SHA3_224 -> 28
        DigestAlgorithm.SHA_256, DigestAlgorithm.SHA3_256 -> 32
        DigestAlgorithm.SHA_384, DigestAlgorithm.SHA3_384 -> 48
        DigestAlgorithm.SHA_512, DigestAlgorithm.SHA3_512 -> 64
        else -> null
    }
