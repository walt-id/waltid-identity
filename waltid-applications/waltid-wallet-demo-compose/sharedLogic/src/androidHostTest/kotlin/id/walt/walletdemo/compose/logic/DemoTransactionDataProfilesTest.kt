package id.walt.walletdemo.compose.logic

import com.sun.net.httpserver.HttpServer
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
        val type = "org.waltid.transaction-data.account-access"
        val result = DemoWalletConfig().resolveDemoTransactionDataProfiles { setOf(type, "unknown") }
        assertEquals(listOf(type), result.profiles.map { it.type })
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
            val body = """[{"type":"org.waltid.transaction-data.account-access","displayName":"Payment","fields":["amount"]}]""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = DemoWalletConfig(transactionDataProfilesUrl = "http://127.0.0.1:${server.address.port}/profiles")
            val result = config.resolveDemoTransactionDataProfiles()
            assertEquals(listOf("org.waltid.transaction-data.account-access"), result.profiles.map { it.type })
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
