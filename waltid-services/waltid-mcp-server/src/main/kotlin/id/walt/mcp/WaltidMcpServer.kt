package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.json.Json

fun createMcpServer(issuer: IssuerClient, version: String): Server {
    val server = Server(
        serverInfo = Implementation(name = "waltid", version = version),
        options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
    )

    server.addTool(
        name = "issuer_list_profiles",
        description = "List the credential profiles configured in walt.id Issuer API 2. " +
            "A profileId identifies the credential to issue.",
        toolAnnotations = ToolAnnotations(readOnlyHint = true, openWorldHint = false),
    ) {
        toolResult { Json.encodeToString(issuer.listProfiles()) }
    }

    return server
}

private suspend fun toolResult(block: suspend () -> String): CallToolResult = try {
    CallToolResult(content = listOf(TextContent(block())))
} catch (e: ServiceException) {
    CallToolResult(content = listOf(TextContent(e.message.orEmpty())), isError = true)
}
