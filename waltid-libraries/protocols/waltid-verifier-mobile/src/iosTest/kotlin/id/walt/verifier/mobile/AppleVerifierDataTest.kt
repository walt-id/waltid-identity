package id.walt.verifier.mobile

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AppleVerifierDataTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun swiftReceivesIndependentPortraitBytes() {
        val source = ByteArray(48 * 1024) { it.toByte() }
        val original = source.copyOf()
        val field = copyVerifierData(source)
        source.fill(0)
        assertEquals(original.size.toULong(), field.length)
        assertContentEquals(original, field.bytes!!.readBytes(original.size))
        assertEquals(0uL, copyVerifierData(byteArrayOf()).length)
    }
}
