@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.elements

import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.ByteStringWrapper
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * The issuer items disclosed for one namespace under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §8.3.2.1.2.3.
 *
 * @constructor For received items, retain each original inner encoding so digest checks reproduce the
 *   issuer bytes.
 */
data class IssuerSignedList(
    /**
     * Ordered items paired with their inner CBOR bytes. The list serializer adds the tag-24 byte string
     * around each item.
     */
    val entries: List<ByteStringWrapper<IssuerSignedItem>>,
) {

    /** Compares the ordered decoded items. To compare encodings, check the retained bytes separately. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as IssuerSignedList

        return entries == other.entries
    }

    /** Uses the ordered decoded items and ignores differences in their retained encodings. */
    override fun hashCode(): Int = 31 * entries.hashCode()

    /** Prepares newly encoded items for inclusion in one issuer namespace. */
    companion object {
        /**
         * Encodes each supplied item and retains the inner CBOR bytes. The namespace labels the enclosing
         * map entry. For disclosure of an existing credential, reuse its original wrappers.
         */
        @OptIn(ExperimentalSerializationApi::class)
        fun fromIssuerSignedItems(items: List<IssuerSignedItem>, namespace: String) =
            IssuerSignedList(items.map { item ->
                ByteStringWrapper(
                    item,
                    item.serialize(namespace)
                )
            })

        private fun IssuerSignedItem.serialize(namespace: String): ByteArray =
            coseCompliantCbor.encodeToByteArray(IssuerSignedItem.serializer(), this)
    }
}
