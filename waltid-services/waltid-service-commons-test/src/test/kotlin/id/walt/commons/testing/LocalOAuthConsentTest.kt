package id.walt.commons.testing

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalOAuthConsentTest {
    @Test
    fun returnsTheDecisionOnlyToTheRegisteredCallbackWithTheOriginalState() {
        val callback = "https://localhost:19443/openid4vci/external/oauth/callback"
        LocalOAuthIdentityProvider(callback).use { idp ->
            val client = HttpClient.newHttpClient()
            fun submit(destination: String, decision: String) = client.send(
                HttpRequest.newBuilder(URI("${idp.baseUrl}/authorize?redirect_uri=$destination&state=state1"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("decision=$decision")).build(), BodyHandlers.discarding()
            )
            assertEquals(400, submit("https://localhost/wrong", "allow").statusCode())
            assertEquals(400, submit(callback, "other").statusCode())
            assertEquals("$callback?error=access_denied&state=state1", submit(callback, "deny").headers().firstValue("location").get())
            assertEquals("$callback?code=local-login&state=state1", submit(callback, "allow").headers().firstValue("location").get())
        }
    }
}
