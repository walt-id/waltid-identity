package id.walt.verifier2.sdjwt

import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.verifier2.useBoundVerifierAddress
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.keys.KeyManager
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.LocalResolver
import id.walt.ktornotifications.core.KtorSessionNotifications
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier2.OSSVerifier2FeatureCatalog
import id.walt.verifier2.OSSVerifier2ServiceConfig
import id.walt.verifier2.VerifierLogCapture
import id.walt.verifier2.assertOmits
import id.walt.verifier2.data.SameDeviceFlowSetup
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.events.Verifier2WebhookRecorder
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.walt.verifier2.testWithPrivateResult
import id.walt.verifier2.verifierModule
import id.walt.verifier2.verifierTestClient
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import io.klogging.Level
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.forms.submitForm
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.Json
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import io.ktor.http.Url
import io.ktor.server.application.Application
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Happy-path SD-JWT VC presentation against verifier2.
 *
 * The shared fixture mints a fresh `dc+sd-jwt` at runtime so [WalletPresentFunctionality2]
 * can attach a live key-binding JWT whose `sd_hash` matches the presented token.
 * That lets VP validation succeed and emit the
 * full success callback sequence.
 */
class IETFSdJwtVcHappyPathVerifier2IntegrationTest {

    private val sdJwtVcDcqlQuery = DcqlQuery(
        credentials = listOf(
            CredentialQuery(
                id = "my_pid",
                format = CredentialFormat.DC_SD_JWT,
                meta = SdJwtVcMeta(
                    vctValues = listOf(SD_JWT_VC_TEST_VCT)
                ),
                claims = listOf(
                    ClaimsQuery(pathStrings = listOf("given_name")),
                    ClaimsQuery(pathStrings = listOf("family_name")),
                    ClaimsQuery(pathStrings = listOf("age_over_18")),
                )
            )
        )
    )

    private val sdjwtvcPolicies = Verification2Session.DefinedVerificationPolicies(
        vc_policies = VCPolicyList(
            listOf(
                CredentialSignaturePolicy()
            )
        )
    )

    private fun verificationSessionSetup(notifications: KtorSessionNotifications): VerificationSessionSetup =
        CrossDeviceFlowSetup(
            core = GeneralFlowConfig(
                dcqlQuery = sdJwtVcDcqlQuery,
                policies = sdjwtvcPolicies,
                notifications = notifications,
            ),
            redirects = Verification2Session.VerificationSessionRedirects(
                successRedirectUri = Url("https://example.com/success?transaction=browser-return"),
            ),
        )

    private val holderKeyFun = suspend {
        KeyManager.resolveSerializedKey(
            """
        {
            "type": "jwk",
            "jwk": {
              "kty": "EC",
              "d": "QN9Y3k_3Hy2OV0C5Pmez_ObEXJKcXonnMg3xTpcLOAg",
              "crv": "P-256",
              "kid": "KmQ8TOSmhg1UV9nQfQaTQ5wwbHrEgOENvJ_3AlEriAw",
              "x": "eTT2WdzlmOWBItdgSmsqB1_BP69wfuwOe1IYvaY1WdI",
              "y": "wbOu3GP02JiOVIRQ_ufWLRNOmDB6seYAabCmsGBfr_4"
            }
          }
    """.trimIndent()
        )
    }

    private val holderDid = "did:key:zDnaeYb7DakQWmYkrLkmsVERAazF5Ya1G5nxbSnQcLJZ8Cr17"

    private suspend fun selectCredentialsForQuery(
        query: DcqlQuery,
        storedCredentials: List<DigitalCredential>,
    ): Map<String, List<DcqlMatcher.DcqlMatchResult>> {
        val dcqlCredentials = storedCredentials.mapIndexed { idx, credential ->
            RawDcqlCredential(
                id = idx.toString(),
                format = credential.format,
                data = credential.credentialData,
                originalCredential = credential,
                disclosures = if (credential is SelectivelyDisclosableVerifiableCredential)
                    credential.disclosures?.map { DcqlDisclosure(it.name, it.value) }
                else null
            )
        }

        val matched = DcqlMatcher.match(query, dcqlCredentials).getOrThrow()
        if (matched.isEmpty()) {
            throw IllegalArgumentException("No matching credential")
        }

        return matched
    }

    @Test
    fun `omitted lifecycle flag keeps sessions reusable`() = verifyLifecycle(null)

    @Test
    fun `explicit reusable sessions accept another presentation`() = verifyLifecycle(true)

    @Test
    fun `single use sessions reject presentations and request fetches after success`() = verifyLifecycle(false)

    @Test
    fun `same device presentation returns to the browser`() = verifyLifecycle(null, sameDevice = true)

    @Test
    fun `same device single success session rejects another presentation`() = verifyLifecycle(false, sameDevice = true)

    private fun verifyLifecycle(reattemptable: Boolean?, sameDevice: Boolean = false) {
        val host = "127.0.0.1"

        Verifier2WebhookRecorder().start().use { webhook ->
        E2ETest(host, 0, true).testBlock(
            features = listOf(OSSVerifier2FeatureCatalog),
            preload = {
                ConfigManager.preloadConfig(
                    "verifier-service", OSSVerifier2ServiceConfig(
                        clientId = null,
                        clientMetadata = ClientMetadata(
                            clientName = "Verifier2",
                            logoUri = "https://images.squarespace-cdn.com/content/v1/609c0ddf94bcc0278a7cbdb4/4d493ccf-c893-4882-925f-fda3256c38f4/Walt.id_Logo_transparent.png"
                        ),
                        urlPrefix = "http://$host/verification-session",
                        urlHost = "openid4vp://authorize"
                    )
                )
            },
            init = {
                DidService.apply {
                    registerResolver(LocalResolver())
                    updateResolversForMethods()
                }
            },
            module = Application::verifierModule
        ) {
            useBoundVerifierAddress()
            val http = verifierTestClient()
            val walletCredential = issueSdJwtVcForHolder(holderDid)

            val (verificationSessionResponse, creationLogs) = testWithPrivateResult("Create verification session") {
                VerifierLogCapture.record {
                    http.post("/verification-session/create") {
                        val base = verificationSessionSetup(webhook.notifications()) as CrossDeviceFlowSetup
                        val configured = if (reattemptable == null) base else base.copy(core = base.core.copy(reattemptable = reattemptable))
                        val setup: VerificationSessionSetup = if (sameDevice) SameDeviceFlowSetup(
                            core = configured.core, urlConfig = configured.urlConfig, redirects = requireNotNull(configured.redirects),
                        ) else configured
                        if (reattemptable == null) {
                            // The default JSON serializer omits default values, including reattemptable=true.
                            setBody(Json.encodeToString<VerificationSessionSetup>(setup))
                        } else {
                            setBody(setup)
                        }
                    }.body<VerificationSessionCreationResponse>()
                }
            }
            assertTrue(creationLogs.any { it.level == Level.TRACE && "Created verification session" in it.message })

            test("Check Verification Session Response") {
                assertTrue {
                    verificationSessionResponse.bootstrapAuthorizationRequestUrl.toString().length < verificationSessionResponse.fullAuthorizationRequestUrl.toString().length
                }
            }

            val sessionId = verificationSessionResponse.sessionId

            val info1 = testWithPrivateResult("View created session") {
                http.get("/verification-session/$sessionId/info")
                    .body<Verification2Session>()
            }

            val nonce = assertNotNull(info1.authorizationRequest.nonce)
            creationLogs.assertOmits(nonce)

            test("Check Verification Session") {
                assertTrue {
                    info1.creationDate.wasWithinLastSeconds()
                }
            }

            if (sameDevice) {
                assertTrue(info1.setup is SameDeviceFlowSetup)
                val missingRedirects = Json.encodeToJsonElement<VerificationSessionSetup>(info1.setup).jsonObject - "redirects"
                val rejected = http.post("/verification-session/create") {
                    contentType(ContentType.Application.Json)
                    setBody(JsonObject(missingRedirects).toString())
                }
                assertEquals(HttpStatusCode.BadRequest, rejected.status)
                for (redirects in listOf(
                    JsonObject(emptyMap()),
                    JsonObject(mapOf("error_redirect_uri" to JsonPrimitive("https://example.com/error"))),
                    JsonObject(mapOf("success_redirect_uri" to JsonPrimitive("https://example.com/success?response_code=configured"))),
                    JsonObject(mapOf("success_redirect_uri" to JsonPrimitive("https://example.com/success?%72esponse_code="))),
                )) {
                    val invalid = JsonObject(missingRedirects + ("redirects" to redirects))
                    assertEquals(HttpStatusCode.BadRequest, http.post("/verification-session/create") {
                        contentType(ContentType.Application.Json)
                        setBody(invalid.toString())
                    }.status)
                }
            }
            assertEquals(reattemptable ?: true, info1.reattemptable)
            assertNull(info1.presentationId)

            // A failed attempt must not consume even a single-use session.
            val failedAttempt = http.submitForm(
                "/verification-session/$sessionId/response",
                Parameters.build {
                    append("state", info1.authorizationRequest.state!!)
                    append("vp_token", """{"my_pid":["invalid-presentation"]}""")
                },
            )
            assertEquals(HttpStatusCode.BadRequest, failedAttempt.status)
            val failedInfo = http.get("/verification-session/$sessionId/info").body<Verification2Session>()
            assertEquals(Verification2Session.VerificationSessionStatus.FAILED, failedInfo.status)
            val failedPresentationId = assertNotNull(failedInfo.presentationId)

            val bootstrapUrl = verificationSessionResponse.bootstrapAuthorizationRequestUrl
            val holderKey = holderKeyFun()
            val selectCallback: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>> = { query ->
                selectCredentialsForQuery(query, listOf(walletCredential))
            }

            val (presentationResult, logs) = VerifierLogCapture.record {
                testWithPrivateResult("Present with wallet") {
                    WalletPresentFunctionality2.walletPresentHandling(
                        holderKey = holderKey,
                        holderDid = holderDid,
                        presentationRequestUrl = bootstrapUrl!!,
                        selectCredentialsForQuery = selectCallback,
                        holderPoliciesToRun = null,
                        runPolicies = null,
                        transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
                    )
                }
            }
            logs.assertOmits(
                requireNotNull(walletCredential.signedWithDisclosures).substringBefore('~'),
                nonce, "John", "Doe", "123 Main St", "1940-01-01",
            )
            val numericTimeClaim = Regex("""\b(exp|nbf|iat)=\d+""")
            assertTrue(logs.none { numericTimeClaim.containsMatchIn(it.message) })
            assertTrue(logs.any { it.level == Level.TRACE && it.logger.endsWith("SdHashCheckSdJwtVPPolicy") })
            assertTrue(logs.any { it.level == Level.DEBUG && "handleDirectPost phases" in it.message })

            test("Verify presentation result") {
                assertTrue { presentationResult.isSuccess }

                val resp = presentationResult.getOrThrow()
                assertTrue("Transmission did not succeed") { resp.transmissionSuccess == true }
                val redirectUri = resp.verifierResponse!!.jsonObject["redirect_uri"]!!.jsonPrimitive.content
                assertTrue(redirectUri.startsWith("https://example.com/success"))
                assertTrue(redirectUri.contains("response_code="))
            }

            val redirect = Url(presentationResult.getOrThrow().verifierResponse!!.jsonObject.getValue("redirect_uri").jsonPrimitive.content)
            val completionCode = assertNotNull(redirect.parameters["response_code"])
            assertEquals(listOf(completionCode), redirect.parameters.getAll("response_code"))
            assertEquals("browser-return", redirect.parameters["transaction"])
            val infoPath = "/verification-session/$sessionId/info"
            suspend fun getInfo(code: String? = null) = http.get(infoPath) {
                code?.let { header("X-Response-Code", it) }
            }
            if (sameDevice) {
                assertEquals(HttpStatusCode.BadRequest, getInfo().status)
                assertEquals(HttpStatusCode.BadRequest, getInfo("wrong").status)
                assertEquals(HttpStatusCode.BadRequest, http.get("$infoPath?response_code=$completionCode").status)
                assertEquals(HttpStatusCode.BadRequest, http.get("$infoPath?response_code=wrong").status)
                assertTrue(webhook.received().all { update ->
                    val view = update.session
                    view["response_code"]?.jsonPrimitive?.contentOrNull == null &&
                        view["presented_credentials"] == null && view["presented_raw_data"] == null
                })
            }
            val info2 = testWithPrivateResult("View presented session") {
                getInfo(completionCode.takeIf { sameDevice }).also {
                    assertEquals("no-store", it.headers[HttpHeaders.CacheControl])
                }.body<Verification2Session>()
            }

            test("Check Verification Session after presentation") {
                assertTrue { info2.attempted }
                assertTrue { info2.status == Verification2Session.VerificationSessionStatus.SUCCESSFUL }

                assertNotNull(info2.presentedCredentials)
                assertEquals(1, info2.presentedCredentials!!.size)
                assertNotNull(info2.presentedCredentials!!["my_pid"])
                assertEquals(1, info2.presentedCredentials!!["my_pid"]!!.size)

                assertNotNull(info2.policyResults)
                assertTrue { info2.policyResults!!.overallSuccess }
                assertEquals(1, info2.policyResults!!.vcPolicies.size)
                assertEquals("my_pid", info2.policyResults!!.vcPolicies.single().queryId)
                assertNull(info2.responseCode)
            }

            test("Emit successful verification callback events") {
                val presentationId = assertNotNull(info2.presentationId)
                assertNotEquals(failedPresentationId, presentationId)
                assertNull(info2.failure)
                val updates = webhook.awaitPresentationEvents(
                    sessionId,
                    presentationId,
                    Verifier2WebhookRecorder.successfulPresentationEvents.drop(1),
                )
                assertEquals(
                    Verifier2WebhookRecorder.successfulPresentationEvents.drop(1).map { it.name },
                    updates.map { it.event },
                )
                assertTrue(updates.all { it.requestId == null })
            }

            val originalId = assertNotNull(info2.presentationId)
            val raw = assertNotNull(info2.presentedRawData)
            val repeated = http.submitForm(
                "/verification-session/$sessionId/response",
                Parameters.build {
                    append("state", raw.state!!)
                    append("vp_token", Json.encodeToString(raw.vpToken))
                },
            )
            assertEquals(if (reattemptable == false) HttpStatusCode.Conflict else HttpStatusCode.OK, repeated.status)
            val nextCode = if (reattemptable == false) completionCode else {
                val body = repeated.body<JsonObject>()
                Url(body.getValue("redirect_uri").jsonPrimitive.content).parameters["response_code"]!!
            }
            if (sameDevice && reattemptable != false) {
                assertNotEquals(completionCode, nextCode)
                assertEquals(HttpStatusCode.BadRequest, getInfo(completionCode).status)
            }
            val latest = getInfo(nextCode.takeIf { sameDevice }).body<Verification2Session>()
            assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, latest.status)
            if (reattemptable == false) {
                assertEquals(originalId, latest.presentationId)
                assertEquals(HttpStatusCode.BadRequest, http.get("/verification-session/$sessionId/request").status)
                assertEquals(HttpStatusCode.BadRequest, http.submitForm("/verification-session/$sessionId/request").status)
            } else {
                assertNotEquals(originalId, latest.presentationId)
                assertEquals(HttpStatusCode.OK, http.get("/verification-session/$sessionId/request").status)
                assertEquals(
                    HttpStatusCode.BadRequest,
                    http.submitForm("/verification-session/$sessionId/request").status,
                    "Unsigned sessions stay on GET; request_uri POST requires a signed Request Object",
                )
                val afterRequest = getInfo(nextCode.takeIf { sameDevice }).body<Verification2Session>()
                assertEquals(latest.presentationId, afterRequest.presentationId)
                assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, afterRequest.status)
                val attemptUpdates = webhook.awaitPresentationEvents(
                    sessionId,
                    assertNotNull(latest.presentationId),
                    Verifier2WebhookRecorder.successfulPresentationEvents.drop(1),
                )
                assertEquals(
                    Verifier2WebhookRecorder.successfulPresentationEvents.drop(1).map { it.name },
                    attemptUpdates.map { it.event },
                )
            }

        }
        }
    }

    private fun Instant.wasWithinLastSeconds(): Boolean {
        val now = Clock.System.now()
        return this <= now && (now - this) <= 1500.milliseconds
    }
}
