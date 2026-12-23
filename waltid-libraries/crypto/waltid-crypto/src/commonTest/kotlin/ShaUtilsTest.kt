import id.walt.crypto.utils.ShaUtils
import kotlin.test.Test
import kotlin.test.assertContentEquals

class ShaUtilsTest {
    @Test
    fun textDigestMatchesOneShotUtf8() {
        val block = "a".repeat(4096)
        for (text in listOf("", block, block + "x", block + block, block + block + "x",
            block.dropLast(1) + "🌍", block + "é", block + '\uD800')) {
            assertContentEquals(ShaUtils.sha256(text.encodeToByteArray()), ShaUtils.sha256(text))
        }
    }
}
