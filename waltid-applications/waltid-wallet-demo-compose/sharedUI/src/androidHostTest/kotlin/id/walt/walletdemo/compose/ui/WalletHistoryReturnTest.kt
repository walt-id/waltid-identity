package id.walt.walletdemo.compose.ui

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalletHistoryReturnTest {
    @Test
    fun restoresOnlyPassivePathsInTheSameWalletIncarnation() {
        val file = object : HistoryReturnFile {
            var text: String? = null
            override fun read(): String? = text
            override fun write(value: String?) { text = value }
        }
        val saved = WalletHistoryPosition("wallet-a", "Presentation", 2,
            listOf("event:one", "event:two", "card:copy1", "technical:copy1"), 36, 17)
        ProtectedHistoryReturn("wallet-a", file).save(saved)
        assertEquals(saved, ProtectedHistoryReturn("wallet-a", file).position)
        assertNull(ProtectedHistoryReturn("wallet-b", file).position)
        assertNull(file.text)
        for (routes in listOf(listOf("event:one", "receipt"), listOf("card:copy1"),
                listOf("event:one", "card:copy1", "technical:replacement"), listOf("event:one", "event:one"))) {
            file.text = Json.encodeToString(saved.copy(routes = routes))
            assertNull(ProtectedHistoryReturn("wallet-a", file).position)
            assertNull(file.text)
        }
    }
}
