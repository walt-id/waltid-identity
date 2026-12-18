package id.walt.walletdemo.compose.logic

import com.sun.net.httpserver.HttpServer
import id.walt.wallet2.mobile.MobileWalletTransactionDataProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DemoTransactionDataProfilesTest {
    @Test
    fun deployedProfilesAreUsedWithoutLocalAdditions() = runTest {
        val profiles = listOf(MobileWalletTransactionDataProfile("deployed-payment", "Payment", listOf("amount")))
        val result = DemoWalletConfig().resolveDemoTransactionDataProfiles { profiles }
        assertEquals(profiles, result.profiles)
        assertNull(result.warning)
    }

    @Test
    fun unavailableProfilesDoNotEnableLocalPaymentTypes() = runTest {
        val result = DemoWalletConfig().resolveDemoTransactionDataProfiles { error("unavailable") }
        assertEquals(emptyList(), result.profiles)
        assertNotNull(result.warning)
    }

    @Test
    fun coldStartupCanLoadProfilesAfterThreeSeconds() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/profiles") { exchange ->
            Thread.sleep(3_500)
            val body = """[{"type":"deployed-payment","displayName":"Payment","fields":["amount"]}]""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = DemoWalletConfig(transactionDataProfilesUrl = "http://127.0.0.1:${server.address.port}/profiles")
            val result = config.resolveDemoTransactionDataProfiles()
            assertEquals(listOf(MobileWalletTransactionDataProfile("deployed-payment", "Payment", listOf("amount"))), result.profiles)
            assertNull(result.warning)
            val missing = config.copy(transactionDataProfilesUrl = "http://127.0.0.1:${server.address.port}/missing")
                .resolveDemoTransactionDataProfiles()
            assertEquals(emptyList(), missing.profiles)
            assertNotNull(missing.warning)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cancellationIsPropagatedInsteadOfBecomingAnUnavailableProfileResult() = runTest {
        val cancellation = assertFailsWith<CancellationException> {
            DemoWalletConfig().resolveDemoTransactionDataProfiles {
                throw CancellationException("foreground refresh superseded")
            }
        }

        assertEquals("foreground refresh superseded", cancellation.message)
    }
}
