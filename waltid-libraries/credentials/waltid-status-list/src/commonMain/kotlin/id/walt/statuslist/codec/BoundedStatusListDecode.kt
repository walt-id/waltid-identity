package id.walt.statuslist.codec

import id.walt.statuslist.compression.GzipCompressor
import id.walt.statuslist.compression.ZlibCompressor
import id.walt.statuslist.encoding.StatusListEncoding
import id.walt.statuslist.encoding.StatusListStringEncoding

/** Bounded decoding for untrusted lists; the one-argument codec API remains compatible. */
fun StatusListCodec.decodeBounded(encoded: String, maxOutputBytes: Int): ByteArray = when (this) {
    TokenStatusListCodec -> TokenStatusListCodec.decode(encoded, maxOutputBytes)
    BitstringStatusListCodec -> GzipCompressor.decompress(
        StatusListEncoding.decode(encoded, StatusListStringEncoding.MultibaseBase64Url), maxOutputBytes,
    )
    StatusList2021Codec -> GzipCompressor.decompress(
        // Preserve the legacy codec's Base64 and the published URL-alphabet examples.
        try { StatusListEncoding.decode(encoded, StatusListStringEncoding.Base64) }
        catch (_: IllegalArgumentException) { StatusListEncoding.decode(encoded, StatusListStringEncoding.Base64Url) },
        maxOutputBytes,
    )
    RevocationList2020Codec -> {
        // The 2020 algorithm specifies ZLIB/Base64; its published example uses GZIP/Base64Url.
        val bytes = try { StatusListEncoding.decode(encoded, StatusListStringEncoding.Base64) }
        catch (_: IllegalArgumentException) { StatusListEncoding.decode(encoded, StatusListStringEncoding.Base64Url) }
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte())
            GzipCompressor.decompress(bytes, maxOutputBytes)
        else ZlibCompressor.decompress(bytes, maxOutputBytes)
    }
    else -> throw IllegalArgumentException("Unsupported status-list codec")
}
