package id.walt.mobile.test.backend

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Generates credential offers from the public EUDI test backend.
 */
object EudiTestBackend {

    private const val ENTRYPOINT = "https://issuer.eudiw.dev/credential_offer"
    private const val VERIFIER_BACKEND = "https://verifier-backend.eudiw.dev"

    /**
     * Pinned test-PKI trust anchor used by the EUDI reference verifier for Request Object signing.
     *
     * The certificate is controlled test material, not learned from an untrusted Request Object.
     */
    val verifierTrustAnchorPem = """
        -----BEGIN CERTIFICATE-----
        MIIC0zCCAnmgAwIBAgIUXRXxkLbUM6+njr/XT0IIw/HA/uowCgYIKoZIzj0EAwMw
        VzEZMBcGA1UEAwwQUElEIElzc3VlciBDQSAwMjEtMCsGA1UECgwkRVVESSBXYWxs
        ZXQgUmVmZXJlbmNlIEltcGxlbWVudGF0aW9uMQswCQYDVQQGEwJFVTAeFw0yNTA0
        MDkwMDAzMzBaFw0zNDA3MDYwMDAzMjlaMFcxGTAXBgNVBAMMEFBJRCBJc3N1ZXIg
        Q0EgMDIxLTArBgNVBAoMJEVVREkgV2FsbGV0IFJlZmVyZW5jZSBJbXBsZW1lbnRh
        dGlvbjELMAkGA1UEBhMCRVUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARkqdLm
        wIlv+SSWr00tAIrt7EAMztgd3w9qA6qEm16yVfsLcyx2f4oIWuH45wa37J9GoNWp
        deo27VoSoNMCzxOYo4IBITCCAR0wEgYDVR0TAQH/BAgwBgEB/wIBADAfBgNVHSME
        GDAWgBRCUFC+ELgQ8J1EXI2/qxAI7ifcSTATBgNVHSUEDDAKBggrgQICAAABBzBD
        BgNVHR8EPDA6MDigNqA0hjJodHRwczovL3ByZXByb2QucGtpLmV1ZGl3LmRldi9j
        cmwvcGlkX0NBX0VVXzAyLmNybDAdBgNVHQ4EFgQUQlBQvhC4EPCdRFyNv6sQCO4n
        3EkwDgYDVR0PAQH/BAQDAgEGMF0GA1UdEgRWMFSGUmh0dHBzOi8vZ2l0aHViLmNv
        bS9ldS1kaWdpdGFsLWlkZW50aXR5LXdhbGxldC9hcmNoaXRlY3R1cmUtYW5kLXJl
        ZmVyZW5jZS1mcmFtZXdvcmswCgYIKoZIzj0EAwMDSAAwRQIhAIavYfC5o0VVLKfg
        TKkzzWgc09hzDMsCl3O2le2sQfG7AiA2soqAN5gtUOLQKWK00DUz22EW79rvaV+V
        JPvfdQeokA==
        -----END CERTIFICATE-----
    """.trimIndent()

    /**
     * EUDI test registrar CA, pinned from the published test PKI's PIDIssuerCA02-UT.cacert.pem.
     * SHA-256: f5d8b03daf986de86202f886b98dc42a05bab4486ba3e262e9c5760bdf5c4500.
     * Also copied in the Swift test helper: this JVM/Android module cannot depend on that Swift module.
     */
    val registrationTrustAnchorPem = """
        -----BEGIN CERTIFICATE-----
        MIIC3TCCAoOgAwIBAgIUEwybFc9Jw+az3r188OiHDaxCfHEwCgYIKoZIzj0EAwMw
        XDEeMBwGA1UEAwwVUElEIElzc3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJ
        IFdhbGxldCBSZWZlcmVuY2UgSW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMB4X
        DTI1MDMyNDIwMjYxNFoXDTM0MDYyMDIwMjYxM1owXDEeMBwGA1UEAwwVUElEIElz
        c3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJIFdhbGxldCBSZWZlcmVuY2Ug
        SW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMFkwEwYHKoZIzj0CAQYIKoZIzj0D
        AQcDQgAEesDKj9rCIcrGj0wbSXYvCV953bOPSYLZH5TNmhTz2xa7VdlvQgQeGZRg
        1PrF5AFwt070wvL9qr1DUDdvLp6a1qOCASEwggEdMBIGA1UdEwEB/wQIMAYBAf8C
        AQAwHwYDVR0jBBgwFoAUYseURyi9D6IWIKeawkmURPEB08cwEwYDVR0lBAwwCgYI
        K4ECAgAAAQcwQwYDVR0fBDwwOjA4oDagNIYyaHR0cHM6Ly9wcmVwcm9kLnBraS5l
        dWRpdy5kZXYvY3JsL3BpZF9DQV9VVF8wMi5jcmwwHQYDVR0OBBYEFGLHlEcovQ+i
        FiCnmsJJlETxAdPHMA4GA1UdDwEB/wQEAwIBBjBdBgNVHRIEVjBUhlJodHRwczov
        L2dpdGh1Yi5jb20vZXUtZGlnaXRhbC1pZGVudGl0eS13YWxsZXQvYXJjaGl0ZWN0
        dXJlLWFuZC1yZWZlcmVuY2UtZnJhbWV3b3JrMAoGCCqGSM49BAMDA0gAMEUCIQCe
        4R9rO4JhFp821kO8Gkb8rXm4qGG/e5/Oi2XmnTQqOQIgfFs+LDbnP2/j1MB4rwZ1
        FgGdpr4oyrFB9daZyRIcP90=
        -----END CERTIFICATE-----
    """.trimIndent()

    /**
     * Explicit test-only status signer, validated against registrationTrustAnchorPem.
     * SHA-256: e62c5d3cc29089acbb934e9811d441cc10e0b6dde8a292c5e4239e632e645419.
     * Mirrored in the independent Swift test target; never used as production trust.
     */
    val registrationStatusSignerPem = """
        -----BEGIN CERTIFICATE-----
        MIIDNzCCAt2gAwIBAgIUSONSyGRckE8twss5mNnMxB8HRZUwCgYIKoZIzj0EAwIw
        XDEeMBwGA1UEAwwVUElEIElzc3VlciBDQSAtIFVUIDAyMS0wKwYDVQQKDCRFVURJ
        IFdhbGxldCBSZWZlcmVuY2UgSW1wbGVtZW50YXRpb24xCzAJBgNVBAYTAlVUMB4X
        DTI2MDcyMzExMTAwM1oXDTI3MTAxNjExMTAwMlowbTEVMBMGA1UEAwwMUElEIERT
        IC0gMDAyMRgwFgYDVQRhDA9MRUlFVS0xMjM0NTY3ODkxLTArBgNVBAoMJEVVREkg
        V2FsbGV0IFJlZmVyZW5jZSBJbXBsZW1lbnRhdGlvbjELMAkGA1UEBhMCVVQwWTAT
        BgcqhkjOPQIBBggqhkjOPQMBBwNCAARGN6sws/wYPaKYMu/amB7nnoYioc3AQ8nN
        bp5Mam0nlFWieB72sc/bcpxxwPNCJ4CxRGS3LEz/XKJ2BIlmuQbCo4IBajCCAWYw
        DAYDVR0TAQH/BAIwADAfBgNVHSMEGDAWgBRix5RHKL0PohYgp5rCSZRE8QHTxzBZ
        BggrBgEFBQcBAQRNMEswSQYIKwYBBQUHMAKGPWh0dHBzOi8vcHJlcHJvZC5wa2ku
        ZXVkaXcuZGV2L2FpYS9QSURJc3N1ZXJDQTAyLVVULmNhY2VydC5wZW0wLgYDVR0g
        BCcwJTAjBgMqAwQwHDAaBggrBgEFBQcCARYOZXhhbXBsZS5wb2xpY3kwGwYDVR0l
        BBQwEgYHKIGMXQUBAgYHKIG1NAQBAjBDBgNVHR8EPDA6MDigNqA0hjJodHRwczov
        L3ByZXByb2QucGtpLmV1ZGl3LmRldi9jcmwvcGlkX0NBX1VUXzAyLmNybDAdBgNV
        HQ4EFgQUi/n2XnNLIPbwSquWtxK3QGPUVr0wDgYDVR0PAQH/BAQDAgeAMBkGCCsG
        AQUFBwEDBA0wCzAJBgcEAIvsTgEBMAoGCCqGSM49BAMCA0gAMEUCIE2P3fwlpoNh
        fcj/RWSWZMS0ZZMOpbwFjoPFB5VYKw9yAiEAyGnVf4/ksE9A9vuWJU2CJddn3GyY
        tb35WncJBuiTRnk=
        -----END CERTIFICATE-----
    """.trimIndent()
    const val registrationStatusListUri = "https://dev.issuer.eudiw.dev/token_status_list/FC/wrprc/f072d541-fa09-4b17-93ac-88d8445401e6"

    private val client by lazy {
        HttpClient {
            expectSuccess = false
            install(HttpCookies)
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 30_000
            }
        }
    }

    data class GeneratedOffer(val offerUrl: String, val txCode: String)

    data class VerifierTransaction(val transactionId: String, val authorizationRequestUri: String)

    fun extractCredentialIdFromOfferUrl(offerUrl: String): String {
        val offerJson = Url(offerUrl).parameters["credential_offer"]
            ?.let { Json.parseToJsonElement(it).jsonObject }
            ?: return "eu.europa.ec.eudi.pid_vc_sd_jwt"

        return offerJson["credential_configuration_ids"]
            ?.jsonArray
            ?.firstOrNull()
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: "eu.europa.ec.eudi.pid_vc_sd_jwt"
    }

    suspend fun generateOffer(credentialId: String = "eu.europa.ec.eudi.pid_vc_sd_jwt"): GeneratedOffer {
        // Step 1: Get entry page, then follow the redirect chain explicitly.
        val entryResponse = getPage(ENTRYPOINT)
        val entryBody = entryResponse.bodyAsText()
        val entryUrl = entryResponse.call.request.url.toString()

        val redirectAction = resolveUrl(entryUrl, extractFormAction(entryBody, "redirect_form"))
        val choiceResponse = postForm(redirectAction, redirectFields(entryBody))
        val choiceBody = choiceResponse.bodyAsText()
        val choiceUrl = choiceResponse.call.request.url.toString()

        // Step 2: Generate pre-authorized offer
        val generateAction = resolveUrl(choiceUrl, extractFormAction(choiceBody, "selectCredential"))
        val preauthResponse = postForm(
            generateAction,
            mapOf(
                credentialId to credentialId,
                "Authorization Code Grant" to "pre_auth_code",
                "credential_offer_URI" to "openid-credential-offer://",
                "proceed" to "Submit",
            ),
        )
        val preauthBody = preauthResponse.bodyAsText()
        val preauthUrl = preauthResponse.call.request.url.toString()

        // Step 3: Follow redirect form to display page
        val displayAction = resolveUrl(preauthUrl, extractFormAction(preauthBody, "redirect_form"))
        val displayResponse = postForm(displayAction, redirectFields(preauthBody))
        val displayBody = displayResponse.bodyAsText()
        val displayUrl = displayResponse.call.request.url.toString()

        // Step 4: Submit country/user data form
        val countryAction = resolveUrl(displayUrl, extractFormAction(displayBody, "selectCountryForm"))
        val authResponse = postForm(
            countryAction,
            mapOf(
                "birthdate" to "1990-01-01",
                "family_name" to "Tester",
                "given_name" to "Alice",
                "nationalities[0][country_code]" to "DE",
                "place_of_birth[0][country]" to "DE",
                "place_of_birth[0][region]" to "Berlin",
                "place_of_birth[0][locality]" to "Berlin",
                "proceed" to "Confirm",
            ),
        )
        val authBody = authResponse.bodyAsText()
        val authUrl = authResponse.call.request.url.toString()

        // Step 5: Follow authorization redirect form
        val authFormAction = resolveUrl(authUrl, extractFormAction(authBody, "redirect_form"))
        val authPageResponse = postForm(authFormAction, redirectFields(authBody))
        val authPageBody = authPageResponse.bodyAsText()

        // Step 6: Extract user_id and authorize
        val userId = extractUserId(authPageBody)
        val authorizeAction = resolveUrl(authPageResponse.call.request.url.toString(), extractFormAction(authPageBody, "authForm"))
        val offerResponse = postForm(
            authorizeAction,
            mapOf(
                "user_id" to userId,
                "proceed" to "Authorize",
            ),
        )
        val offerBody = offerResponse.bodyAsText()

        // Step 7: Extract final payload with tx_code and url_data
        val finalPayload = Json.parseToJsonElement(extractPayload(offerBody)).jsonObject
        return generatedOfferFromFinalPayload(finalPayload)
    }

    internal fun generatedOfferFromFinalPayload(finalPayload: JsonObject): GeneratedOffer {
        val txCodeValue = finalPayload["tx_code"]?.jsonPrimitive?.content
            ?: error("final payload missing tx_code")
        val offerUrl = finalPayload["url_data"]?.jsonPrimitive?.content
            ?: error("final payload missing url_data")
        val credentialOffer = Url(offerUrl).parameters["credential_offer"]
            ?.let { Json.parseToJsonElement(it).jsonObject }
            ?: error("credential_offer query parameter missing from url_data")
        credentialOffer["grants"]
            ?.jsonObject
            ?.get("urn:ietf:params:oauth:grant-type:pre-authorized_code")
            ?.jsonObject
            ?.get("tx_code")
            ?.jsonObject
            ?: error("credential offer missing tx_code metadata")

        return GeneratedOffer(offerUrl = offerUrl, txCode = txCodeValue)
    }

    suspend fun createVerifierTransaction(credentialId: String = "eu.europa.ec.eudi.pid_vc_sd_jwt"): VerifierTransaction {
        val intendedUseId = resolveVerifierIntendedUseId()
        val payload = buildVerifierTransactionPayload(credentialId, intendedUseId)

        val response = requestText(
            url = "$VERIFIER_BACKEND/ui/presentations/v2",
            method = HttpMethod.Post,
            body = payload.toString(),
            contentType = ContentType.Application.Json,
        )
        val responseJson = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val transactionId = responseJson["transaction_id"]?.jsonPrimitive?.content
            ?: error("No transaction_id in verifier response: $responseJson")
        val authRequestUri = responseJson["authorization_request_uri"]?.jsonPrimitive?.content
            ?: error("No authorization_request_uri in verifier response: $responseJson")

        return VerifierTransaction(transactionId, authRequestUri)
    }

    private suspend fun resolveVerifierIntendedUseId(): String {
        val response = requestText("$VERIFIER_BACKEND/ui/intended-uses")
        val responseJson = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return intendedUseIdFromResponse(responseJson)
    }

    internal fun intendedUseIdFromResponse(response: JsonObject): String {
        val intendedUses = response["intended_uses"] as? JsonArray
            ?: error("EUDI verifier response did not contain an intended_uses array")

        return intendedUses.asSequence()
            .mapNotNull { intendedUse ->
                (intendedUse as? JsonObject)
                    ?.get("intended_use_id")
                    ?.let { it as? JsonPrimitive }
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
            }
            .firstOrNull()
            ?: error("EUDI verifier exposes no configured intended use")
    }

    internal fun buildVerifierTransactionPayload(credentialId: String, intendedUseId: String): JsonObject =
        buildJsonObject {
            put("dcql_query", buildDcqlQuery(credentialId))
            put("nonce", JsonPrimitive(Uuid.random().toString()))
            put("request_uri_method", JsonPrimitive("post"))
            put("profile", JsonPrimitive("openid4vp"))
            put("authorization_request_uri", JsonPrimitive("openid4vp://"))
            put("intended_use_id", JsonPrimitive(intendedUseId))
        }

    suspend fun waitForVerifierSuccess(transactionId: String, timeoutMs: Long = 90_000) {
        val mark = TimeSource.Monotonic.markNow()
        while (true) {
            if (mark.elapsedNow() > timeoutMs.milliseconds) {
                error("Verifier did not confirm presentation within ${timeoutMs}ms")
            }

            val response = client.get("$VERIFIER_BACKEND/ui/presentations/$transactionId/events")
            val body = response.bodyAsText()
            if (body.isNotBlank() && verifierEventsConfirmPresentation(body)) {
                return
            }

            delay(2000.milliseconds)
        }
    }

    internal fun verifierEventsConfirmPresentation(body: String): Boolean {
        val events = when (val responseElement = Json.parseToJsonElement(body)) {
            is JsonArray -> responseElement
            is JsonObject -> when (val eventsField = responseElement["events"]) {
                is JsonArray -> eventsField
                null -> error("Verifier events response did not contain an events field")
                else -> error("Verifier events field was not an array")
            }
            else -> error("Unexpected verifier events response shape")
        }
        for (event in events) {
            val eventObject = event as? JsonObject ?: error("Verifier event was not an object")
            val name = (eventObject["event"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("Verifier event did not contain a string event name")
            when (name) {
                "FailedToRetrieve request",
                "Wallet failed to post response",
                "Verifier failed to get wallet",
                "Presentation expired",
                "Attestation status check failed" -> error("Verifier reported failure event: $name")

                "Wallet response posted", "Verifier got wallet response" -> {
                    val walletResponse = eventObject["wallet_response"] as? JsonObject
                        ?: error("Verifier event did not contain a wallet response: $name")
                    val walletError = walletResponse["error"]
                    check(walletError == null || walletError == JsonNull) {
                        "Verifier reported a wallet error: $name"
                    }
                    val vpToken = walletResponse["vp_token"] as? JsonObject
                    check(vpToken != null && vpToken.isNotEmpty()) {
                        "Verifier wallet response did not contain vp_token: $name"
                    }
                    return true
                }
            }
        }
        return false
    }

    internal fun buildDcqlQuery(credentialId: String): JsonElement {
        val format: String
        val meta: JsonObject

        when {
            credentialId.contains("ehic") &&
                (credentialId.contains("sd_jwt") || credentialId.contains("jwt_vc")) -> {
                format = "dc+sd-jwt"
                meta = buildJsonObject {
                    putJsonArray("vct_values") {
                        add("urn:eudi:ehic:1")
                    }
                }
            }
            credentialId.contains("sd_jwt") || credentialId.contains("jwt_vc") -> {
                format = "dc+sd-jwt"
                meta = buildJsonObject {
                    putJsonArray("vct_values") {
                        // The reference verifier's registration grants this VCT, not legacy PID aliases.
                        add("urn:eudi:pid:1")
                    }
                }
            }
            credentialId.contains("mdl") -> {
                format = "mso_mdoc"
                meta = buildJsonObject {
                    put("doctype_value", JsonPrimitive("org.iso.18013.5.1.mDL"))
                }
            }
            else -> {
                format = "mso_mdoc"
                meta = buildJsonObject {
                    put("doctype_value", JsonPrimitive("eu.europa.ec.eudi.pid.1"))
                }
            }
        }

        return buildJsonObject {
            putJsonArray("credentials") {
                addJsonObject {
                    put("id", JsonPrimitive("identity"))
                    put("format", JsonPrimitive(format))
                    put("meta", meta)
                }
            }
        }
    }

    private suspend fun getPage(url: String): HttpResponse = requestText(url = url)

    private suspend fun postForm(url: String, fields: Map<String, String>): HttpResponse {
        val body = fields.entries.joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value)}"
        }
        return requestText(
            url = url,
            method = HttpMethod.Post,
            body = body,
            contentType = ContentType.Application.FormUrlEncoded,
        )
    }

    private suspend fun requestText(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        body: String? = null,
        contentType: ContentType? = null,
    ): HttpResponse {
        var currentUrl = url
        var currentMethod = method
        var currentBody = body

        repeat(10) {
            val response = client.request(currentUrl) {
                this.method = currentMethod
                accept(ContentType.Any)
                contentType?.let { contentType(it) }
                if (currentBody != null) {
                    setBody(currentBody)
                }
            }

            val status = response.status
            if (status.value in 300..399) {
                val location = response.headers[HttpHeaders.Location]
                    ?: error("Redirect from $currentUrl did not include a Location header")
                currentUrl = resolveUrl(currentUrl, location)
                val nextMethod = if (status == HttpStatusCode.TemporaryRedirect || status == HttpStatusCode.PermanentRedirect) {
                    currentMethod
                } else {
                    HttpMethod.Get
                }
                currentMethod = nextMethod
                currentBody = if (nextMethod == HttpMethod.Get) null else currentBody
                return@repeat
            }

            if (status.value !in 200..299) {
                val errorBody = response.bodyAsText()
                error("HTTP ${status.value} from $currentUrl: $errorBody")
            }

            return response
        }

        error("Too many redirects while requesting $url")
    }

    private fun extractFormAction(html: String, formId: String): String {
        val formRegex = Regex("""<form\s[^>]*id="$formId"[^>]*>""")
        val formTag = formRegex.find(html)?.value
            ?: error("Form '$formId' not found in HTML")
        val actionRegex = Regex("""action="([^"]+)"""")
        val actionMatch = actionRegex.find(formTag)
            ?: error("No action attribute in form '$formId'")
        return htmlUnescape(actionMatch.groups[1]?.value ?: error("Action group not found"))
    }

    internal fun extractPayload(html: String): String {
        return extractInput(html, "payload") ?: error("Payload not found in HTML")
    }

    internal fun redirectFields(html: String): Map<String, String> = buildMap {
        put("payload", extractPayload(html))
        extractInput(html, "payload_jwt")?.let { put("payload_jwt", it) }
    }

    private fun extractInput(html: String, name: String): String? {
        val regex = Regex("""(?s)name=["']${Regex.escape(name)}["']\s+value=(["'])(.*?)\1\s*/?>""")
        return regex.find(html)?.groups?.get(2)?.value?.let(::htmlUnescape)
    }

    private fun extractUserId(html: String): String {
        val regex = Regex("""name="user_id"\s+value="([^"]+)"""")
        val match = regex.find(html)
        if (match != null) return match.groups[1]?.value ?: error("user_id group not found")

        val uuidRegex = Regex("""value="([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"""")
        val uuidMatch = uuidRegex.find(html) ?: error("user_id not found in HTML")
        return uuidMatch.groups[1]?.value ?: error("UUID group not found")
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http")) return relative
        val base = Url(baseUrl)
        return URLBuilder(base).apply {
            encodedPath = relative
        }.buildString()
    }

    private fun htmlUnescape(text: String): String =
        text.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&amp;", "&")

    private fun urlEncode(value: String): String = value.encodeURLParameter()
}
