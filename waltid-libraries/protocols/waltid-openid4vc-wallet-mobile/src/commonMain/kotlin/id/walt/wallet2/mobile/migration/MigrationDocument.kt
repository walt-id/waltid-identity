package id.walt.wallet2.mobile.migration

import dev.whyoleg.cryptography.BinarySize.Companion.bits
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.PBKDF2
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

/** RFC 7518 §8.8 recommends 16–128 octets for PBES2-HS256+A128KW. Import accepts existing files. */
public fun validExportPassphrase(passphrase: String): Boolean {
    if (passphrase.length > 128) return false
    val bytes = try {
        passphrase.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return false
    }
    return try { bytes.size in 16..128 } finally { bytes.fill(0) }
}

/** Compact JWE with the password and content algorithms required by TS10 §5. */
internal object MigrationDocument {
    const val maxPlaintext = 4 * 1024 * 1024
    const val maxFile = (maxPlaintext + 2) / 3 * 4 + 2048
    private const val algorithm = "PBES2-HS256+A128KW"
    private const val iterations = 210_000
    private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val provider get() = CryptographyProvider.Default

    suspend fun write(plaintext: ByteArray, password: CharArray, destination: Sink) = withContext(Dispatchers.Default) {
        require(plaintext.size <= maxPlaintext) { "Wallet data exceeds the migration file limit" }
        require(validExportPassphrase(password.concatToString())) { "Use 16–128 UTF-8 bytes for the export passphrase" }
        val salt = CryptographyRandom.nextBytes(16)
        val header = buildJsonObject {
            put("alg", algorithm)
            put("enc", "A128GCM")
            put("p2c", iterations)
            put("p2s", base64.encode(salt))
        }
        val aad = base64.encode(header.toString().encodeToByteArray())
        val cek = CryptographyRandom.nextBytes(16)
        val kek = deriveKey(password, salt, iterations)
        try {
            val wrapped = wrapMigrationKey(kek, cek, true)
            val key = provider.get(AES.GCM).keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, cek)
            val encrypted = key.cipher().encrypt(plaintext, aad.encodeToByteArray())
            val document = listOf(aad, base64.encode(wrapped), base64.encode(encrypted, 0, 12),
                base64.encode(encrypted, 12, encrypted.size - 16), base64.encode(encrypted, encrypted.size - 16))
            destination.write(document.joinToString(".").encodeToByteArray())
            destination.flush()
        } finally {
            cek.fill(0)
            kek.fill(0)
        }
    }

    suspend fun read(source: Source, password: CharArray): ByteArray = withContext(Dispatchers.Default) {
        require(!source.request(maxFile + 1L)) { "Migration file exceeds the supported size" }
        val parts = source.readByteArray().decodeToString(throwOnInvalidSequence = true).split('.', limit = 6)
        require(parts.size == 5 && parts[0].length <= 1536 && parts[1].length == 32 &&
            parts[2].length == 16 && parts[4].length == 22 && parts[3].length <= (maxPlaintext + 2) / 3 * 4) {
            "Choose a supported wallet migration file"
        }
        val header = Json.parseToJsonElement(base64.decode(parts[0]).decodeToString()).jsonObject
        require(header["alg"] == JsonPrimitive(algorithm) && header["enc"] == JsonPrimitive("A128GCM") &&
            "zip" !in header && "crit" !in header) { "Unsupported migration encryption" }
        val count = header["p2c"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull
        require(count != null && count in 1000..1_000_000) { "Unsupported migration password work factor" }
        val salt = base64.decode(header.getValue("p2s").jsonPrimitive.content)
        require(salt.size in 8..128) { "Unsupported migration salt" }
        val kek = deriveKey(password, salt, count)
        try {
            val cek = wrapMigrationKey(kek, base64.decode(parts[1]), false)
            try {
                val key = provider.get(AES.GCM).keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, cek)
                val encrypted = base64.decode(parts[2]) + base64.decode(parts[3]) + base64.decode(parts[4])
                key.cipher().decrypt(encrypted, parts[0].encodeToByteArray()).also { require(it.size <= maxPlaintext) }
            } finally {
                cek.fill(0)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalArgumentException("Could not unlock the file. Check the passphrase and choose the original file.")
        } finally {
            kek.fill(0)
        }
    }

    private suspend fun deriveKey(password: CharArray, salt: ByteArray, count: Int): ByteArray {
        val bytes = password.concatToString().encodeToByteArray()
        return try {
            provider.get(PBKDF2).secretDerivation(SHA256, count, 128.bits, algorithm.encodeToByteArray() + 0.toByte() + salt)
                .deriveSecretToByteArray(bytes)
        } finally {
            bytes.fill(0)
        }
    }
}

internal expect fun wrapMigrationKey(kek: ByteArray, key: ByteArray, wrap: Boolean): ByteArray
