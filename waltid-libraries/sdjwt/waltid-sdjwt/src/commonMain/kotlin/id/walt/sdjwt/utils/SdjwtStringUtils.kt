package id.walt.sdjwt.utils

import kotlin.io.encoding.Base64

object SdjwtStringUtils {

    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    internal fun String.decodeFromBase64Url(): ByteArray {
        // Decode complete Base64 quanta into their final destination without materializing
        // a second disclosure-sized array for the ASCII input.
        val blockSize = 4096
        if (length <= blockSize || length % 4 == 1 || '=' in this) return base64Url.decode(this)
        val decoded = ByteArray(length / 4 * 3 + length % 4 * 3 / 4)
        val block = ByteArray(blockSize)
        var written = 0
        var offset = 0
        while (offset < length) {
            val count = minOf(block.size, length - offset)
            for (i in 0 until count) {
                val code = this[offset + i].code
                if (code > 127) return base64Url.decode(this)
                block[i] = code.toByte()
            }
            written += base64Url.decodeIntoByteArray(block, decoded, written, endIndex = count)
            offset += count
        }
        return decoded
    }
}
