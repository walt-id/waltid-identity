package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.minutes

private val walletId = Param("walletId", "string", "Wallet ID from wallet_create.")
private val requestUrl = Param("requestUrl", "string", "Presentation request URL (openid4vp://...).")

fun Server.addWalletTools(wallet: ServiceClient) {
    tool(
        name = "wallet_create",
        description = "Create a wallet with a new secp256r1 key and did:jwk. Keep the walletId: it is needed by all " +
            "other wallet tools.",
    ) {
        val id = wallet.post("/wallet", JsonObject(emptyMap())).asObject().required("walletId")
        try {
            val path = "/wallet/${pathId("walletId", id)}"
            val key = wallet.post("$path/keys/generate", buildJsonObject {
                put("backend", "jwk")
                put("keyType", "secp256r1")
            }).asObject()
            val did = wallet.post("$path/dids/create", buildJsonObject {
                put("method", "jwk")
                put("keyId", key.required("keyId"))
            }).asObject()
            buildJsonObject {
                put("walletId", id)
                put("did", did.required("did"))
            }
        } catch (e: ServiceException) {
            throw ServiceException("Wallet $id was created, but its key or DID was not: ${e.message}", e)
        }
    }

    tool(
        name = "wallet_list_credentials",
        description = "List the credentials stored in a wallet, without their claims.",
        params = listOf(walletId),
        readOnly = true,
    ) { args ->
        JsonArray(wallet.get(args.credentials()).asObjects().map {
            JsonObject(it.pick("id", "format", "issuer", "label", "addedAt"))
        })
    }

    tool(
        name = "wallet_receive",
        description = "Accept a pre-authorized credential offer and store the credentials in a wallet. " +
            "An offer can be used once.",
        params = listOf(
            walletId,
            Param("offerUrl", "string", "Offer URL (openid-credential-offer://...), for example from issuer_create_offer."),
            Param("txCode", "string", "Transaction code, if the issuer sent one to the holder.", required = false),
        ),
    ) { args ->
        val received = wallet.post("${args.credentials()}/receive", buildJsonObject {
            put("offerUrl", args.string("offerUrl"))
            args.optionalString("txCode")?.let { put("txCode", it) }
        }).asObject()
        buildJsonObject {
            received.pick("credentialIds", "failure").forEach { (name, value) -> put(name, value) }
            // Values are issuer transaction IDs; the configuration IDs are enough to say what is still pending
            val deferred = (received["deferredTransactionIds"] as? JsonObject).orEmpty().keys
            if (deferred.isNotEmpty()) put("deferred", JsonArray(deferred.map(::JsonPrimitive)))
        }
    }

    tool(
        name = "wallet_preview_presentation",
        description = "Show who is asking for credentials, which claims they want and which stored credentials match. " +
            "Shares nothing. Claim values are left out.",
        params = listOf(walletId, requestUrl),
        readOnly = true,
    ) { args ->
        wallet.preview(args).toJson()
    }

    tool(
        name = "wallet_present",
        description = "Present credentials to a verifier. The user is asked to approve the exact claims first, and " +
            "nothing is shared unless they accept. Only required claims are shared.",
        params = listOf(
            walletId,
            requestUrl,
            Param(
                "credentialIds", "array",
                "IDs of the credentials to use. Needed only when several match, see wallet_preview_presentation.",
                required = false,
            ),
        ),
    ) { args ->
        val preview = wallet.preview(args)
        val allowedIds = args.optionalArray("credentialIds")?.map {
            (it as? JsonPrimitive)?.takeIf { id -> id.isString }?.content
                ?: throw ServiceException("credentialIds must contain strings.")
        }
        val selection = preview.select(allowedIds?.toSet())
        if (!approved(preview.consentMessage(selection))) {
            return@tool buildJsonObject { put("status", "DECLINED_BY_USER") }
        }

        // The wallet fetches the request again on every step, and approval can take minutes
        if (wallet.preview(args) != preview) {
            throw ServiceException("The request or the wallet changed during approval. Nothing was shared; try again.")
        }

        val path = "${args.credentials()}/present"
        val token = wallet.post("$path/build-vp-token", buildJsonObject {
            put("requestUrl", args.string("requestUrl"))
            put("selectedCredentialOptions", JsonArray(selection.map {
                JsonObject(it.pick("queryId", "credentialId"))
            }))
            put("selectedDisclosureOptions", JsonArray(emptyList())) // no optional claims
            preview.keyId?.let { put("keyId", it) }
        }).asObject()
        val sent = wallet.post("$path/send-response", buildJsonObject {
            put("requestUrl", args.string("requestUrl"))
            token.pick("vpToken", "idToken").forEach { (name, value) -> put(name, value) }
        }).asObject()

        if (!sent.bool("transmission_success")) {
            throw ServiceException("The verifier did not confirm the presentation. It may still have received it.")
        }
        buildJsonObject {
            put("status", "SENT")
            sent.pick("redirect_to").forEach { (name, value) -> put(name, value) }
        }
    }
}

private fun Args.credentials() = "/wallet/${pathId("walletId", string("walletId"))}/credentials"

private suspend fun ServiceClient.preview(args: Args): PresentationPreview {
    val response = post("${args.credentials()}/present/preview?includeDetails=true", buildJsonObject {
        put("requestUrl", args.string("requestUrl"))
    }).asObject()
    if (!response.bool("valid")) {
        val error = response["error"] as? JsonObject
        throw ServiceException(
            "The wallet cannot answer this request: ${error?.string("message") ?: error?.string("code") ?: "invalid request"}",
        )
    }
    return PresentationPreview(response)
}

/** Fails closed: a client that cannot ask its user cannot present. */
private suspend fun ClientConnection.approved(message: String): Boolean = try {
    val schema = ElicitRequestParams.RequestedSchema(properties = emptyMap())
    createElicitation(message, schema, RequestOptions(timeout = 5.minutes)).action == ElicitResult.Action.Accept
} catch (e: McpException) {
    throw ServiceException(
        "The user could not be asked for approval, so nothing was shared. " +
            "This tool needs an MCP client that supports elicitation.",
        e,
    )
}
