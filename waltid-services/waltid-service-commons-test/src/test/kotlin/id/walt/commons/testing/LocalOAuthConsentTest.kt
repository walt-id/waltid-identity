package id.walt.commons.testing

import id.walt.commons.auth.ExternalIdTokenValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalOAuthConsentTest {
    @Test
    fun returnsTheDecisionOnlyToTheRegisteredCallbackWithTheOriginalState() {
        val callback = "https://localhost:19443/openid4vci/external/oauth/callback"
        LocalOAuthIdentityProvider(callback).use { idp ->
            val client = HttpClient.newHttpClient()
            fun submit(destination: String, decision: String) = client.send(
                HttpRequest.newBuilder(URI("${idp.baseUrl}/authorize?redirect_uri=$destination&state=state1&client_id=issuer-api&nonce=n1"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("decision=$decision")).build(), BodyHandlers.discarding()
            )
            assertEquals(400, submit("https://localhost/wrong", "allow").statusCode())
            assertEquals(400, submit(callback, "other").statusCode())
            assertEquals("$callback?error=access_denied&state=state1", submit(callback, "deny").headers().firstValue("location").get())
            val redirect = submit(callback, "allow").headers().firstValue("location").get()
            val code = UUID.fromString(redirect.substringAfter("?code=").substringBefore("&"))
            assertEquals("$callback?code=$code&state=state1", redirect)
            fun redeem() = client.send(
                HttpRequest.newBuilder(URI("${idp.baseUrl}/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("code=$code")).build(), BodyHandlers.ofString()
            )
            val token = Json.parseToJsonElement(redeem().body()).jsonObject.getValue("id_token").jsonPrimitive.content
            val validator = assertNotNull(ExternalIdTokenValidator.create(idp.trust, "issuer-api"))
            assertNotNull(validator.validate(token, "n1"))
            assertNull(validator.validate(token, "n2"))
            assertEquals(400, redeem().statusCode())
        }
    }
}
