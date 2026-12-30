package id.walt.mcp

import io.ktor.client.*
import io.ktor.client.engine.java.*
import io.ktor.client.plugins.*
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered

fun main() {
    // stdout carries the protocol, so anything else that prints must go to stderr.
    val protocolOut = System.out
    System.setOut(System.err)

    val issuerUrl = System.getenv("WALTID_ISSUER_URL") ?: "http://localhost:7005"
    val version = IssuerClient::class.java.`package`.implementationVersion ?: "dev"

    runBlocking {
        HttpClient(Java) {
            install(HttpTimeout) { requestTimeoutMillis = 30_000 }
        }.use { http ->
            val closed = CompletableDeferred<Unit>()
            val session = createMcpServer(IssuerClient(http, issuerUrl), version).createSession(
                StdioServerTransport(
                    input = System.`in`.asSource().buffered(),
                    output = protocolOut.asSink().buffered(),
                )
            )
            session.onClose { closed.complete(Unit) }
            closed.await()
        }
    }
}
