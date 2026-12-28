package id.walt.trust.service

import com.sun.net.httpserver.HttpServer
import id.walt.trust.fetcher.SourceFetcher
import java.net.InetSocketAddress

/** Callers hold the JUnit global resource lock while overriding the loopback policy. */
internal suspend fun withTrustListServer(
    body: String,
    contentType: String? = null,
    status: Int = 200,
    test: suspend (String) -> Unit
) = withTrustListServer({ body }, contentType, status, test)

/** Serves what [body] returns at the time of each request. */
internal suspend fun withTrustListServer(
    body: () -> String,
    contentType: String? = null,
    status: Int = 200,
    test: suspend (String) -> Unit
) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/list") { exchange ->
        val bytes = body().toByteArray()
        contentType?.let { exchange.responseHeaders.add("Content-Type", it) }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    val previousConfig = SourceFetcher.securityConfig
    server.start()
    try {
        SourceFetcher.securityConfig = previousConfig.copy(allowedHosts = setOf("127.0.0.1"), blockLoopback = false)
        test("http://127.0.0.1:${server.address.port}/list")
    } finally {
        SourceFetcher.securityConfig = previousConfig
        server.stop(0)
    }
}
