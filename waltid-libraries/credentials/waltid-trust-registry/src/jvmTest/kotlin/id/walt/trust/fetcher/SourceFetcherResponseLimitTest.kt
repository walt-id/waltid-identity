package id.walt.trust.fetcher

import com.sun.net.httpserver.HttpServer
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** WAL-1807: the fetcher refuses a body over [FetcherSecurityConfig.maxResponseBytes], declared or not. */
class SourceFetcherResponseLimitTest {

    private val limit = 1024L
    private val config = FetcherSecurityConfig(maxResponseBytes = limit)
    private var previousLoopbackExplicit = false
    private var previousLoopback = false

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/declared") { exchange ->
            val body = ByteArray(limit.toInt() + 1) { 'a'.code.toByte() }
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        createContext("/chunked") { exchange ->
            exchange.sendResponseHeaders(200, 0) // no Content-Length
            exchange.responseBody.use { out -> repeat(limit.toInt() + 1) { out.write('a'.code) } }
        }
        createContext("/fits") { exchange ->
            val body = "é".repeat(limit.toInt() / 2).encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

    @BeforeEach
    fun allowLoopback() {
        previousLoopbackExplicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        previousLoopback = PrivateNetworkGuardSettings.allowLoopback
        PrivateNetworkGuardSettings.allowLoopback = true
    }

    @AfterEach
    fun restore() {
        server.stop(0)
        if (previousLoopbackExplicit) PrivateNetworkGuardSettings.allowLoopback = previousLoopback
        else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
    }

    @Test
    fun `a body over the limit with a declared size is refused`() = runBlocking {
        val result = SourceFetcher.fetch(url("/declared"), config)
        assertFalse(result.success, "$result")
        assertEquals("Response exceeds the maximum size of $limit bytes", result.error)
    }

    @Test
    fun `a body over the limit without a declared size is refused`() = runBlocking {
        val result = SourceFetcher.fetch(url("/chunked"), config)
        assertFalse(result.success, "$result")
        assertEquals("Response exceeds the maximum size of $limit bytes", result.error)
    }

    @Test
    fun `a body of exactly the limit is read and decoded`() = runBlocking {
        val result = SourceFetcher.fetch(url("/fits"), config)
        assertTrue(result.success, "$result")
        assertEquals("é".repeat(limit.toInt() / 2), result.content)
    }

    @Test
    fun `an exception text names a URL without its query`() {
        val error = SourceFetcherCommon.errorText(
            IllegalStateException("Request timeout has expired [url=https://cdn.example.org/tl.xml?sig=SECRET, request_timeout=30000 ms]")
        )
        assertEquals("Request timeout has expired [url=https://cdn.example.org/tl.xml?…, request_timeout=30000 ms]", error)
    }
}
