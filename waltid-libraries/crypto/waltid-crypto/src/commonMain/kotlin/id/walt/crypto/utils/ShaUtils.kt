package id.walt.crypto.utils

import org.kotlincrypto.hash.sha1.SHA1
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.io.encoding.Base64
private val base64UrlNoPad = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

object ShaUtils {

    // Helper to calculate SHA-256 and then Base64URL encode from a String
    fun calculateSha256Base64Url(input: String): String =
        base64UrlNoPad.encode(sha256(input))

    // Helper to calculate SHA-256 and then Base64URL encode from a ByteArray
    fun sha256Base64Url(input: ByteArray): String =
        base64UrlNoPad.encode(SHA256().digest(input))

    // Raw SHA-256 digest of a ByteArray
    fun sha256(input: ByteArray): ByteArray = SHA256().digest(input)

    /** SHA-256 of UTF-8 text. Large compact credentials and disclosures consist entirely of ASCII. */
    fun sha256(input: String): ByteArray {
        val blockSize = 4096
        if (input.length <= blockSize) return sha256(input.encodeToByteArray())
        val digest = SHA256()
        val block = ByteArray(blockSize)
        var offset = 0
        while (offset < input.length) {
            val count = minOf(block.size, input.length - offset)
            for (i in 0 until count) {
                val code = input[offset + i].code
                if (code > 127) {
                    // The preceding blocks were ASCII, so this starts on a UTF-8 character boundary.
                    return digest.digest(input.encodeToByteArray(startIndex = offset))
                }
                block[i] = code.toByte()
            }
            digest.update(block, 0, count)
            offset += count
        }
        return digest.digest()
    }

    // Raw SHA-1 digest of a ByteArray
    fun sha1(input: ByteArray): ByteArray = SHA1().digest(input)

    // SHA-1 as uppercase hex with ':' separator (e.g. "AB:CD:EF...")
    fun sha1HexColon(input: ByteArray): String =
        sha1(input).joinToString(":") { it.toUByte().toString(16).padStart(2, '0').uppercase() }

}
