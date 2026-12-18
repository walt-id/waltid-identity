package id.walt.wallet2.mobile

import kotlinx.serialization.json.*

/** A successful details grant has one distinct issuer dataset for each fixture configuration. */
internal fun issuanceToken(vararg configurations: String, type: String = "Bearer"): String = buildJsonObject {
    put("access_token", "access")
    put("token_type", type)
    putJsonArray("authorization_details") {
        for (id in configurations) addJsonObject {
            put("type", "openid_credential")
            put("credential_configuration_id", id)
            putJsonArray("credential_identifiers") { add("$id-dataset") }
        }
    }
}.toString()
