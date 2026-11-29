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
