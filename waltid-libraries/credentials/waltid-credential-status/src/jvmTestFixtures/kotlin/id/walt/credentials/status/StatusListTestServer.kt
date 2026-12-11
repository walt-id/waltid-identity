package id.walt.credentials.status

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Loopback status responses for tests that exercise a consumer's production HTTP client. */
class StatusListTestServer(private val mediaType: String) : AutoCloseable {
    @Volatile var body: ByteArray = byteArrayOf()
    val requests = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/list") { exchange ->
            requests.incrementAndGet()
            val bytes = body
            exchange.responseHeaders.add("Content-Type", mediaType)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    val uri: String get() = "http://127.0.0.1:${server.address.port}/list"
    override fun close() = server.stop(0)
}
