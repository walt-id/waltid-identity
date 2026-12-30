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

    val version = ServiceClient::class.java.`package`.implementationVersion ?: "dev"

    runBlocking {
        HttpClient(Java) {
            install(HttpTimeout) { requestTimeoutMillis = 30_000 }
        }.use { http ->
            val closed = CompletableDeferred<Unit>()
            val server = createMcpServer(
                issuer = ServiceClient(http, "Issuer API 2", env("WALTID_ISSUER_URL", "http://localhost:7005")),
                verifier = ServiceClient(http, "Verifier API 2", env("WALTID_VERIFIER_URL", "http://localhost:7004")),
                wallet = ServiceClient(
                    http, "Wallet API 2", env("WALTID_WALLET_URL", "http://localhost:7006"),
                    bearerToken = System.getenv("WALTID_WALLET_TOKEN")?.ifBlank { null },
                ),
                version = version,
            )
            val session = server.createSession(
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

private fun env(name: String, default: String) = System.getenv(name)?.ifBlank { null } ?: default
