package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

fun Server.addVerifierTools(verifier: ServiceClient) {
    tool(
        name = "verifier_create_session",
        description = "Ask a wallet to present credentials (OpenID4VP). Returns a requestUrl for the wallet " +
            "(see wallet_preview_presentation) and a sessionId for verifier_get_session. " +
            "Request only the claims that are needed.",
        params = listOf(
            Param(
                "dcqlQuery", "object",
                "DCQL query. SD-JWT example: {\"credentials\":[{\"id\":\"pid\",\"format\":\"dc+sd-jwt\"," +
                    "\"meta\":{\"vct_values\":[\"<vct>\"]},\"claims\":[{\"path\":[\"given_name\"]}]}]}. " +
                    "Other formats: jwt_vc_json with meta.type_values, for example " +
                    "[[\"VerifiableCredential\",\"OpenBadgeCredential\"]]; mso_mdoc with meta.doctype_value and " +
                    "claim paths [namespace, element].",
            ),
            Param(
                "policies", "array",
                "Credential policies that replace the defaults [\"signature\", \"credential-status\"]. " +
                    "Omit to keep the defaults.",
                required = false,
            ),
        ),
    ) { args ->
        val query = args.optionalObject("dcqlQuery") ?: throw ServiceException("dcqlQuery is required.")
        val session = verifier.post("/verification-session/create", buildJsonObject {
            put("flow_type", "cross_device")
            putJsonObject("core_flow") {
                put("dcql_query", query)
                args.optionalArray("policies")?.let { policies ->
                    putJsonObject("policies") { put("vc_policies", policies) }
                }
            }
        }).asObject()
        buildJsonObject {
            put("sessionId", session.required("sessionId"))
            put("requestUrl", session.required("bootstrapAuthorizationRequestUrl"))
        }
    }

    tool(
        name = "verifier_get_session",
        description = "Get the result of a verification session. Only status SUCCESSFUL means the presentation " +
            "was verified.",
        params = listOf(
            Param("sessionId", "string", "sessionId from verifier_create_session."),
            Param(
                "includeClaims", "boolean",
                "Also return the presented claims. They are personal data, so ask for them only when needed.",
                required = false,
            ),
        ),
        readOnly = true,
    ) { args ->
        val session = verifier.get("/verification-session/${pathId("sessionId", args.string("sessionId"))}/info").asObject()
        buildJsonObject {
            put("sessionId", session.required("id"))
            session.pick("status", "statusReason", "expirationDate").forEach { (name, value) -> put(name, value) }
            (session["failure"] as? JsonObject)?.string("reason")?.let { put("failureReason", it) }
            (session["policy_results"] as? JsonObject)?.let { put("policies", policySummary(it)) }
            if (args.flag("includeClaims")) {
                val presented = session["presented_credentials"] as? JsonObject ?: JsonObject(emptyMap())
                put("claims", JsonObject(presented.mapValues { (_, credentials) ->
                    JsonArray(credentials.asObjects().mapNotNull { it["credentialData"] })
                }))
            }
        }
    }
}

/** Names and outcomes only: full policy results can quote the presented claims. */
private fun policySummary(results: JsonObject): JsonArray {
    val specific = (results["specific_vc_policies"] as? JsonObject).orEmpty().values.flatMap { it.asObjects() }
    return JsonArray((results.objects("vc_policies") + specific).map { result ->
        buildJsonObject {
            put("policy", (result["policy"] as? JsonObject)?.get("policy") ?: JsonPrimitive("unknown"))
            put("success", result.bool("success"))
        }
    })
}
