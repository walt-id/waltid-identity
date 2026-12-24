package id.walt.wallet2.mobile.migration

import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.PasswordBasedDecrypter
import com.nimbusds.jose.crypto.PasswordBasedEncrypter
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlin.test.*

class MigrationJweInteropTest {
    @Test fun exportChecksUtf8BytesWithoutRestrictingImport() = runTest {
        val payload = "{}".encodeToByteArray()
        assertFalse(validExportPassphrase("a".repeat(16) + '\uD800'))
        for (size in listOf(15, 16, 128, 129)) {
            val text = "é".repeat(size / 2) + "a".repeat(size % 2)
            val sink = Buffer()
            if (size == 16 || size == 128) {
                MigrationDocument.write(payload, text.toCharArray(), sink)
                assertContentEquals(payload, MigrationDocument.read(sink, text.toCharArray()))
            } else {
                assertFailsWith<IllegalArgumentException> { MigrationDocument.write(payload, text.toCharArray(), sink) }
                assertTrue(sink.exhausted())
            }
        }
        val external = JWEObject(JWEHeader(JWEAlgorithm.PBES2_HS256_A128KW, EncryptionMethod.A128GCM), Payload(payload))
        external.encrypt(PasswordBasedEncrypter("short", 16, 4096))
        val input = Buffer().apply { writeString(external.serialize()) }
        assertContentEquals(payload, MigrationDocument.read(input, "short".toCharArray()))
    }

    /** Produced by Python cryptography AESGCM and aes_key_wrap with hashlib.pbkdf2_hmac. */
    @Test fun readsFixedExternalDocument() = runTest {
        val compact = "eyJhbGciOiJQQkVTMi1IUzI1NitBMTI4S1ciLCJlbmMiOiJBMTI4R0NNIiwicDJzIjoiQUFFQ0F3UUZCZ2NJQ1FvTERBME9EdyIsInAyYyI6NDA5Nn0.5_q-r-w2McrVTYYjDTlIQmqWpeQb7gGT.AAECAwQFBgcICQoL.ildgpSFzh5PRAHk4oUCOa5kxAuJLKeeeuX_eIxGz6fsRlzXf7Fio_vKeZzkROOH4pKKVfHLG4Vw1mDuicoXPUO26Gcbx9XctNGpt.5CNv5EnW7A9YGPSnrT8_5Q"
        val source = Buffer().apply { writeString(compact) }
        val expected = """{"transactionLog":[],"listOfCredentials":[],"nonDeviceBoundCredentials":[]}"""
        assertEquals(expected, MigrationDocument.read(source, "wallet-fixture-v1".toCharArray()).decodeToString())
    }

    @Test
    fun nimbusReadsAndWritesTheTs10ProfileWithUtf8Passwords() = runTest {
        val password = "Synthetic 🔑 árvíz 迁移"
        val payload = """{"transactionLog":[],"listOfCredentials":[],"nonDeviceBoundCredentials":[]}"""
        val independent = JWEObject(JWEHeader(JWEAlgorithm.PBES2_HS256_A128KW, EncryptionMethod.A128GCM), Payload(payload))
        independent.encrypt(PasswordBasedEncrypter(password, 16, 4096))
        fun source(text: String) = Buffer().apply { writeString(text) }
        assertEquals(payload, MigrationDocument.read(source(independent.serialize()), password.toCharArray()).decodeToString())
        val output = Buffer()
        MigrationDocument.write(payload.encodeToByteArray(), password.toCharArray(), output)
        val wire = output.readString()
        val decoded = JWEObject.parse(wire)
        decoded.decrypt(PasswordBasedDecrypter(password))
        assertEquals(payload, decoded.payload.toString())
        val parts = wire.split('.').toMutableList()
        parts[4] = (if (parts[4][0] == 'A') "B" else "A") + parts[4].drop(1)
        assertFailsWith<IllegalArgumentException> { MigrationDocument.read(source(parts.joinToString(".")), password.toCharArray()) }
        assertFailsWith<IllegalArgumentException> { MigrationDocument.read(source(wire), "incorrect".toCharArray()) }
    }
}
