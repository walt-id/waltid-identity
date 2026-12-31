package id.walt.verifier.mobile

import kotlin.test.*

class ElementPreviewTest {
    @Test
    fun preservesScalarAndPortraitTypes() {
        assertEquals("false", elementText(byteArrayOf(0xf4.toByte())))
        assertEquals("-1", elementText(byteArrayOf(0x20)))
        assertEquals("day", elementText(byteArrayOf(0xd9.toByte(), 3, 0xec.toByte(), 0x63, 100, 97, 121)))
        val bytes = byteArrayOf(0x42, -1, 0)
        assertNull(elementText(bytes))
        assertContentEquals(byteArrayOf(-1, 0), elementBinary(bytes))
        assertNull(elementBinary(null))
    }
}
