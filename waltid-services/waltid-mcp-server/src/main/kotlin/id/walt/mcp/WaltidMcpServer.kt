package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

fun createMcpServer(issuer: ServiceClient, verifier: ServiceClient, wallet: ServiceClient, version: String) = Server(
    serverInfo = Implementation(name = "waltid", version = version),
    options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
).apply {
    addIssuerTools(issuer)
    addVerifierTools(verifier)
    addWalletTools(wallet)
}
