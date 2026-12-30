package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

fun Server.addIssuerTools(issuer: ServiceClient) {
    tool(
        name = "issuer_list_profiles",
        description = "List the credential profiles configured in walt.id Issuer API 2. " +
            "A profileId identifies the credential to issue.",
        readOnly = true,
    ) {
        JsonArray(issuer.get("/issuer2/profiles").asObjects().map {
            JsonObject(it.pick("profileId", "name", "credentialConfigurationId", "issuerDid"))
        })
    }

    tool(
        name = "issuer_create_offer",
        description = "Create a pre-authorized credential offer from a profile. Returns an offerUrl for a wallet " +
            "(see wallet_receive) and a sessionId for issuer_get_session. Anyone holding the offerUrl can claim " +
            "the credential, so share it only with the intended holder.",
        params = listOf(
            Param("profileId", "string", "Profile to issue, from issuer_list_profiles."),
            Param(
                "credentialData", "object",
                "Claims to override. They are merged over the profile's default data, so use the same structure, " +
                    "for example {\"given_name\": \"Alice\"} for SD-JWT or {\"credentialSubject\": {...}} for W3C.",
                required = false,
            ),
        ),
    ) { args ->
        val offer = issuer.post("/issuer2/credential-offers", buildJsonObject {
            put("profileId", args.string("profileId"))
            put("authMethod", "PRE_AUTHORIZED")
            args.optionalObject("credentialData")?.let { data ->
                putJsonObject("runtimeOverrides") { put("credentialData", data) }
            }
        }).asObject()
        buildJsonObject {
            put("sessionId", offer.required("offerId"))
            put("offerUrl", offer.required("credentialOffer"))
            offer.pick("profileId", "expiresAt").forEach { (name, value) -> put(name, value) }
        }
    }

    tool(
        name = "issuer_get_session",
        description = "Get the status of an issuance session, including why it failed. Issued claims are left out.",
        params = listOf(Param("sessionId", "string", "sessionId from issuer_create_offer.")),
        readOnly = true,
    ) { args ->
        val session = issuer.get("/issuer2/sessions/${pathId("sessionId", args.string("sessionId"))}").asObject()
        JsonObject(
            session.pick(
                "sessionId", "status", "statusReason", "isClosed", "failure", "expiresAt",
                "profileId", "credentialConfigurationId", "issuedCredentialFormat", "deferredStatus",
            ),
        )
    }
}
