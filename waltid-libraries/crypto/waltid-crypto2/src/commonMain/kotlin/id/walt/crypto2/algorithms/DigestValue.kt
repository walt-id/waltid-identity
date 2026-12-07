package id.walt.crypto2.algorithms

import id.walt.crypto2.serialization.BinaryData

/**
 * Precomputed message digest with its algorithm. Pass this to operations that accept an already hashed message.
 *
 * @constructor Supply a nonempty digest. Known algorithms require the exact output length.
 */
data class DigestValue(
    /** Hash algorithm used on the original message. */
    val algorithm: DigestAlgorithm,
    /** Digest bytes in binary form. */
    val value: BinaryData,
) {
    /** Creates a digest from raw bytes with the same length checks as the primary constructor. */
    constructor(algorithm: DigestAlgorithm, value: ByteArray) : this(algorithm, BinaryData(value))

    init {
        require(value.size > 0) { "Digest value cannot be empty" }
        algorithm.outputSizeBytes?.let { expectedSize ->
            require(value.size == expectedSize) {
                "${algorithm.name} digest must be $expectedSize bytes"
            }
        }
    }
}
