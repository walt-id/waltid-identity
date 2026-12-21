package id.walt.wallet2.persistence.encryption

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class DatabaseEncryptionKeyTest {
    @Test
    fun keyOwnsItsBytesAndRedactsDiagnostics() {
        val input = byteArrayOf(13, 37)
        val key = DatabaseEncryptionKey(input)
        input.fill(0)
        key.material.fill(0)
        assertContentEquals(byteArrayOf(13, 37), key.material)
        assertEquals("DatabaseEncryptionKey(material=<redacted>)", key.toString())
    }
}
