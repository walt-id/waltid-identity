@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.elements

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborElement
import org.kotlincrypto.random.CryptoRand

/**
 * One issuer claim covered by a digest in the MSO under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §9.1.2.5. Retain the original encoding for digest
 * verification.
 *
 * @constructor Supply the original salt for a received item. Use create to generate a salt for a new item.
 */
@Serializable
data class IssuerSignedItem(
    /** Digest ID unique within this namespace in the signed MSO. */
    @SerialName(PROP_DIGEST_ID)
    val digestId: UInt,

    /**
     * Unpredictable per-item salt of at least 16 bytes. The caller must meet this requirement and keep the
     * array unchanged.
     */
    @SerialName(PROP_RANDOM)
    @ByteString
    val random: ByteArray,

    /** Element identifier within the issuer namespace. */
    @SerialName(PROP_ELEMENT_ID)
    val elementIdentifier: String,

    /** CBOR value covered by the issuer digest, including any value tags. */
    @SerialName(PROP_ELEMENT_VALUE)
    val elementValue: CborElement
) {

    /** Creates fresh issuer items for a document being issued. */
    companion object {
        internal const val PROP_DIGEST_ID = "digestID"
        internal const val PROP_RANDOM = "random"
        internal const val PROP_ELEMENT_ID = "elementIdentifier"
        internal const val PROP_ELEMENT_VALUE = "elementValue"

        /**
         * Generates a fresh 24-byte random salt. Assign a distinct digest ID for each item in the
         * namespace.
         */
        fun create(digestId: UInt, elementIdentifier: String, elementValue: CborElement): IssuerSignedItem {
            val randomSalt = CryptoRand.nextBytes(ByteArray(24)) // must be at least 16 bytes

            val issuerSignedItem = IssuerSignedItem(digestId, randomSalt, elementIdentifier, elementValue)

            return issuerSignedItem
        }
    }

    /** Compares all decoded fields, including the salt bytes. Equal items can have different CBOR encodings. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IssuerSignedItem) return false

        if (digestId != other.digestId) return false
        if (!random.contentEquals(other.random)) return false
        if (elementIdentifier != other.elementIdentifier) return false
        if (elementValue != other.elementValue) return false

        return true
    }

    /**
     * Includes the salt contents and decoded element fields. This hash is unsuitable for checking an MSO
     * digest.
     */
    override fun hashCode(): Int {
        var result = digestId.hashCode()
        result = 31 * result + random.contentHashCode()
        result = 31 * result + elementIdentifier.hashCode()
        result = 31 * result + elementValue.hashCode()
        return result
    }
}
