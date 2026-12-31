package id.walt.wallet2.mobile

import android.app.Activity
import android.content.Intent
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import android.os.ResultReceiver
import android.service.credentials.CredentialProviderService
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.registry.provider.RegistryManager
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponse
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialProvider
import id.walt.wallet2.mobile.digitalcredentials.MatcherCredentialSelection
import id.walt.wallet2.mobile.digitalcredentials.MatcherSelectedRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.nativeAppOrigin
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

private const val EXTRA_CREDENTIAL_SET_ID =
    "androidx.credentials.registry.provider.extra.CREDENTIAL_SET_ID"
private const val EXTRA_CREDENTIAL_SET_ELEMENT_LENGTH =
    "androidx.credentials.registry.provider.extra.CREDENTIAL_SET_ELEMENT_LENGTH"
private const val EXTRA_CREDENTIAL_SET_ELEMENT_ID_PREFIX =
    "androidx.credentials.registry.provider.extra.CREDENTIAL_SET_ELEMENT_ID_"
private const val EXTRA_CREDENTIAL_SET_ELEMENT_METADATA_PREFIX =
    "androidx.credentials.registry.provider.extra.CREDENTIAL_SET_ELEMENT_METADATA_"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDigitalCredentialProviderTest {
    @Test
    fun extractsTheOfficialProviderRequestAndUsesTheAuthenticatedNativeCallerOrigin() {
        val signature = Signature(byteArrayOf(1, 2, 3, 4))
        val intent = providerIntent(
            requestJson = """{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}""",
            packageName = "id.walt.caller",
            signingInfo = signingInfo(signature),
            selectedCredentialSet = selectedCredentialSetExtras(),
        )

        val input = AndroidDigitalCredentialProvider.parse(intent, """{"apps":[]}""")

        assertEquals(listOf("opaque-entry"), input.request.selectedRegistryEntryIds)
        assertEquals(
            nativeAppOrigin(signature.toByteArray()),
            input.request.verifiedOrigin,
        )
        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, input.request.protocol)
    }

    @Test
    fun rejectsAClaimedBrowserOriginWhenTheCallerIsNotAllowlisted() {
        val intent = providerIntent(
            requestJson = """{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}""",
            packageName = "id.walt.untrusted-browser",
            signingInfo = signingInfo(Signature(byteArrayOf(5, 6, 7, 8))),
            origin = "https://verifier.example",
            selectedCredentialSet = selectedCredentialSetExtras(),
        )

        assertFailsWith<IllegalStateException> {
            AndroidDigitalCredentialProvider.parse(intent, """{"apps":[]}""")
        }
    }

    /**
     * A Credential Manager request without a selected credential set is refused, and specifically not
     * treated as "the platform asserted no selection".
     *
     * This wallet registers through `RegistryManager`, so the platform always reports what the user
     * picked. Accepting the absence would produce `selectedRegistryEntryIds = []`, which
     * `Wallet.previewDigitalCredentialPresentation` reads as unrestricted matching over the whole
     * store.
     *
     * The envelope offers a single alternative because that is the one shape whose *protocol request*
     * resolution needs no attribution, so a missing selection could otherwise pass unnoticed.
     */
    @Test
    fun rejectsARegistryRequestThatCarriesNoSelectedCredentialSet() {
        val intent = providerIntent(
            requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
            packageName = "id.walt.caller",
            signingInfo = signingInfo(Signature(byteArrayOf(1, 2, 3, 4))),
        )

        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parse(intent, """{"apps":[]}""")
        }
    }

    /**
     * The refusal happens during extraction, before any wallet is consulted. `extract` is the only
     * boundary between Credential Manager and credential matching, so nothing downstream can receive a
     * request built from a missing selection.
     */
    @Test
    fun refusesAMissingSelectionBeforeProducingAnyPlatformNeutralRequest() {
        val extraction = runCatching {
            AndroidDigitalCredentialProvider.parse(
                providerIntent(
                    requestJson = """{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}""",
                    packageName = "id.walt.caller",
                    signingInfo = signingInfo(Signature(byteArrayOf(1, 2, 3, 4))),
                ),
                """{"apps":[]}""",
            )
        }

        assertNull(extraction.getOrNull())
        // And the same intent with a selection added does produce one, so the absence is what failed.
        assertEquals(
            listOf("opaque-entry"),
            AndroidDigitalCredentialProvider.parse(
                providerIntent(
                    requestJson = """{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}""",
                    packageName = "id.walt.caller",
                    signingInfo = signingInfo(Signature(byteArrayOf(1, 2, 3, 4))),
                    selectedCredentialSet = selectedCredentialSetExtras(),
                ),
                """{"apps":[]}""",
            ).request.selectedRegistryEntryIds,
        )
    }

    private companion object {
        // Issue once so Robolectric's provider resets cannot change the certificate encoding.
        // Each delivery test still registers the mdoc in a fresh wallet.
        val providerMdoc by lazy { runBlocking { WalletDigitalCredentialPresentationTest().issueProviderMdoc() } }
    }

    @Test
    fun repliesStayWithTheirSelectedRequestEvenWhenBothOfferTheSameProtocol() =
        checkProviderReplies(providerMdoc, multisigned = false)

    @Test
    fun multisignedProviderResponsesRefusalsAndDismissalsStayWithTheirSelection() =
        checkProviderReplies(providerMdoc, multisigned = true)

    @Test
    @OptIn(ExperimentalDigitalCredentialApi::class)
    fun signedTypeErrorsAllowOnePlatformReplyOrDismissalWithoutAPreview() = runTest {
        val caller = Signature(byteArrayOf(1, 2, 3, 4))
        val origin = nativeAppOrigin(caller.toByteArray())
        val (wallet, request) = WalletDigitalCredentialPresentationTest().registeredMdocRequest(providerMdoc)
        try {
            val verifiers = List(2) { JWKKey.generate(KeyType.Ed25519) }
            val claims = buildJsonObject {
                put("response_type", "vp_token")
                put("response_mode", "dc_api.jwt")
                put("nonce", "n")
                put("expected_origins", buildJsonArray { add(JsonPrimitive(origin)) })
                put("dcql_query", Json.parseToJsonElement(request.dataJson).jsonObject.getValue("dcql_query"))
            }

            suspend fun checkReply(protocol: String, jws: String, missing: Boolean) {
                fun input() = AndroidDigitalCredentialProvider.parse(
                    providerIntent(
                        requestJson = """{"protocol":"$protocol","data":{"request":$jws}}""",
                        packageName = "id.walt.caller",
                        signingInfo = signingInfo(caller),
                        selectedCredentialSet = selectedCredentialSetExtras(
                            credentials = listOf(request.selectedRegistryEntryIds.single() to null),
                        ),
                    ),
                    """{"apps":[]}""",
                )
                val selected = input()
                val error = assertFailsWith<DcApiRequestObjectTypeException> { selected.previewOpenId4Vp(wallet) }
                assertEquals(missing, error.missing)
                assertEquals(origin, error.origin)
                assertEquals(protocol, error.protocol.value)
                val result = selected.errorResponse(wallet, "invalid_request")
                val reply = assertNotNull(PendingIntentHandler.retrieveGetCredentialResponse(result))
                assertEquals(
                    Json.parseToJsonElement("""{"protocol":"$protocol","data":{"error":"invalid_request"}}"""),
                    Json.parseToJsonElement(assertIs<DigitalCredential>(reply.credential).credentialJson),
                )
                assertFailsWith<IllegalStateException> { selected.errorResponse(wallet, "invalid_request") }

                val dismissed = input()
                assertFailsWith<DcApiRequestObjectTypeException> { dismissed.previewOpenId4Vp(wallet) }
                dismissed.discard()
                assertFailsWith<IllegalStateException> { dismissed.errorResponse(wallet, "invalid_request") }
            }

            val singlePayload = JsonObject(claims + ("client_id" to JsonPrimitive("verifier"))).toString().encodeToByteArray()
            val sharedPayload = claims.toString().encodeToByteArray()
            for (typ in listOf(null, "JWT")) {
                val header = buildJsonObject { typ?.let { put("typ", it) } }
                val compact = verifiers.first().signJws(singlePayload, header)
                checkReply(DigitalCredentialProtocols.OPENID4VP_SIGNED, JsonPrimitive(compact).toString(), typ == null)

                val signatures = verifiers.mapIndexed { index, key ->
                    val headers = header + ("client_id" to JsonPrimitive("verifier-$index"))
                    val (encodedHeader, _, signature) = key.signJws(sharedPayload, headers).split('.')
                    """{"protected":"$encodedHeader","signature":"$signature"}"""
                }
                val multi = """{"payload":"${sharedPayload.encodeToBase64Url()}","signatures":[${signatures.joinToString()}]}"""
                checkReply(DigitalCredentialProtocols.OPENID4VP_MULTISIGNED, multi, typ == null)
            }
        } finally { wallet.close() }
    }

    @OptIn(ExperimentalDigitalCredentialApi::class)
    private fun checkProviderReplies(
        mdoc: WalletDigitalCredentialPresentationTest.ProviderMdoc,
        multisigned: Boolean,
    ) = runTest {
        val signature = Signature(byteArrayOf(1, 2, 3, 4))
        val fixture = WalletDigitalCredentialPresentationTest()
        val (wallet, request) = if (multisigned) {
            fixture.registeredMultisignedMdocRequest(mdoc, nativeAppOrigin(signature.toByteArray()))
        } else {
            fixture.registeredMdocRequest(mdoc)
        }
        val deliveries = mutableListOf<String>()
        fun input(id: String) = AndroidDigitalCredentialProvider.parse(
            providerIntent(
                requestJson = """{"protocol":"${request.protocol}","data":${request.dataJson}}""",
                packageName = "id.walt.caller",
                signingInfo = signingInfo(signature),
                selectedCredentialSet = selectedCredentialSetExtras(credentials = listOf(request.selectedRegistryEntryIds.single() to null)),
                receiver = object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        deliveries += id
                    }
                },
            ),
            """{"apps":[]}""",
        )
        try {
            val first = input("first")
            val second = input("second")
            val preview = first.previewOpenId4Vp(wallet)
            val other = second.previewOpenId4Vp(wallet)
            val review = wallet.reviewDigitalCredentialPresentation(
                preview.requestId, PresentationSelection(listOf(preview.credentialOptions.single().selection)),
            )
            val response = wallet.submitDigitalCredentialPresentation(review)
            assertFailsWith<IllegalArgumentException> { second.response(response) }
            val reply = assertNotNull(PendingIntentHandler.retrieveGetCredentialResponse(first.response(response)))
            val json = Json.parseToJsonElement(assertIs<DigitalCredential>(reply.credential).credentialJson).jsonObject
            assertEquals(request.protocol, json["protocol"]?.jsonPrimitive?.content)
            assertEquals(Json.parseToJsonElement(response.dataJson), json["data"])
            assertTrue("vp_token" in json.getValue("data").jsonObject)
            assertFailsWith<IllegalArgumentException> { first.response(response) }

            val refusal = second.errorResponse(wallet, "access_denied")
            val error = assertNotNull(PendingIntentHandler.retrieveGetCredentialResponse(refusal))
            val envelope = Json.parseToJsonElement(assertIs<DigitalCredential>(error.credential).credentialJson).jsonObject
            assertEquals(request.protocol, envelope["protocol"]?.jsonPrimitive?.content)
            assertEquals("""{"error":"access_denied"}""", envelope.getValue("data").toString())
            assertFailsWith<IllegalStateException> {
                wallet.reviewDigitalCredentialPresentation(other.requestId, PresentationSelection(listOf(other.credentialOptions.single().selection)))
            }
            val largeInput = input("large")
            val largeID = largeInput.previewOpenId4Vp(wallet).requestId
            val large = DigitalCredentialResponse(largeID, request.protocol, """{"vp_token":"${"A".repeat(250_000)}"}""")
            val result = largeInput.response(large)
            assertTrue(result.getBooleanExtra("androidx.credentials.provider.EXTRA_PASS_IT_BY_RESULT_RECEIVER", false))
            assertFailsWith<IllegalArgumentException> { largeInput.response(large) }
            assertEquals(listOf("large"), deliveries)

            val late = input("late")
            val previewID = late.previewOpenId4Vp(wallet).requestId
            val expired = DigitalCredentialResponse(previewID, request.protocol, response.dataJson, kotlin.time.Instant.DISTANT_PAST)
            assertFailsWith<IllegalArgumentException> { late.response(expired) }
            // A delivery error ends the operation, even if the host later receives a good result.
            assertFailsWith<IllegalArgumentException> {
                late.response(DigitalCredentialResponse(previewID, request.protocol, response.dataJson))
            }
            val dismissed = input("dismissed")
            dismissed.previewOpenId4Vp(wallet)
            dismissed.discard()
            assertFailsWith<IllegalStateException> { dismissed.errorResponse(wallet, "access_denied") }
            assertFailsWith<IllegalStateException> { dismissed.previewOpenId4Vp(wallet) }
        } finally { wallet.close() }
    }

    @Test
    fun writesOfficialCredentialManagerCancellationAndFailures() {
        val cancellationIntent = Intent()
        AndroidDigitalCredentialProvider.setCancellation(cancellationIntent)
        assertIs<GetCredentialCancellationException>(
            PendingIntentHandler.retrieveGetCredentialException(cancellationIntent),
        )

        val failureIntent = Intent()
        AndroidDigitalCredentialProvider.setFailure(failureIntent)
        val failure = assertIs<GetCredentialUnknownException>(
            PendingIntentHandler.retrieveGetCredentialException(failureIntent),
        )
        assertEquals("Digital credential presentation failed", failure.errorMessage)
    }

    @OptIn(ExperimentalDigitalCredentialApi::class)
    private fun providerIntent(
        requestJson: String,
        packageName: String,
        signingInfo: SigningInfo,
        origin: String? = null,
        selectedCredentialSet: Bundle? = null,
        receiver: ResultReceiver? = null,
    ): Intent {
        val option = GetDigitalCredentialOption(requestJson)
        if (receiver != null) {
            option.requestData.putParcelable("androidx.credentials.provider.EXTRA_LARGE_PAYLOAD_RESULT_RECEIVER", receiver)
        }
        val frameworkOption = android.credentials.CredentialOption.Builder(
            option.type,
            option.requestData,
            option.candidateQueryData,
        ).build()
        val callingApp = if (origin == null) {
            android.service.credentials.CallingAppInfo(packageName, signingInfo)
        } else {
            android.service.credentials.CallingAppInfo(packageName, signingInfo, origin)
        }
        return Intent().putExtra(
            CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST,
            android.service.credentials.GetCredentialRequest(callingApp, listOf(frameworkOption)),
        ).also { intent ->
            selectedCredentialSet?.let(intent::putExtras)
        }
    }

    /**
     * The intent extras Credential Manager adds for a registry-based selection, in the shape
     * `ProviderGetCredentialRequest.selectedCredentialSet` reads them back from. The keys are private
     * to `androidx.credentials.registry.provider`, so they are written literally rather than through an
     * API that does not exist for providers.
     */
    private fun selectedCredentialSetExtras(
        credentialSetId: String = "req:0;null",
        credentials: List<Pair<String, String?>> = listOf(
            "opaque-entry" to """{"dc_request_index":0,"dcql_cred_id":"pid"}""",
        ),
    ): Bundle = Bundle().apply {
        putString(EXTRA_CREDENTIAL_SET_ID, credentialSetId)
        putInt(EXTRA_CREDENTIAL_SET_ELEMENT_LENGTH, credentials.size)
        credentials.forEachIndexed { index, (credentialId, metadata) ->
            putString("$EXTRA_CREDENTIAL_SET_ELEMENT_ID_PREFIX$index", credentialId)
            metadata?.let { putString("$EXTRA_CREDENTIAL_SET_ELEMENT_METADATA_PREFIX$index", it) }
        }
    }

    private fun signingInfo(signature: Signature): SigningInfo = SigningInfo().also { signingInfo ->
        Shadow.extract<ShadowSigningInfo>(signingInfo).apply {
            setSignatures(arrayOf(signature))
            setPastSigningCertificates(arrayOf(signature))
        }
    }

    @Test
    fun resolvesASingleRequestEnvelopeAndPreservesSelectedOpaqueEntries() {
        val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
            requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
            verifiedOrigin = "https://verifier.example",
            selection = openId4VpSelection(requestIndex = 0, registryEntryIds = listOf("opaque-entry")),
        )

        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, request.protocol)
        assertEquals("n", Json.parseToJsonElement(request.dataJson).jsonObject["nonce"].toString().trim('"'))
        assertEquals(listOf("opaque-entry"), request.selectedRegistryEntryIds)
    }

    /**
     * With one alternative there is nothing to attribute, so a matcher that supplies no index is not
     * an error: index 0 is the only possibility.
     */
    @Test
    fun resolvesAnUnattributedSelectionWhenTheVerifierOffersOneAlternative() {
        val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
            requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
            verifiedOrigin = "https://verifier.example",
            selection = AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "",
                credentials = listOf("opaque-entry" to ""),
            ),
        )

        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, request.protocol)
        assertEquals(listOf("opaque-entry"), request.selectedRegistryEntryIds)
    }

    /**
     * The alternative the user chose is answered even though the wallet also supports the entry at index
     * 0. The two entries differ only in `nonce`, so answering the wrong one produces a response bound to
     * a request the user was never shown.
     */
    @Test
    fun answersTheAlternativeTheMatcherAttributedTheSelectionTo() {
        val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
            requestJson = """
                {"requests":[
                  {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"first"}},
                  {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"second"}}
                ]}
            """.trimIndent(),
            verifiedOrigin = "https://verifier.example",
            selection = openId4VpSelection(requestIndex = 1, registryEntryIds = listOf("oid4vp-entry")),
        )

        assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, request.protocol)
        assertEquals("second", Json.parseToJsonElement(request.dataJson).jsonObject["nonce"].toString().trim('"'))
    }

    /**
     * When both OpenID4VP and Annex C are offered, the matcher-attributed one wins in either array
     * order; the wallet has no protocol preference of its own to apply.
     */
    @Test
    fun answersTheMatcherSelectedProtocolWhateverOrderTheVerifierOffers() {
        val annexCFirst = """
            {"requests":[
              {"protocol":"org-iso-mdoc","data":{"deviceRequest":"d"}},
              {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}
            ]}
        """.trimIndent()
        val openId4VpFirst = """
            {"requests":[
              {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}},
              {"protocol":"org-iso-mdoc","data":{"deviceRequest":"d"}}
            ]}
        """.trimIndent()

        // Annex C selected, listed first and then second. Its matcher names only the protocol, so the
        // resolution is by protocol in both orders. The leading `7` is multipaz's combination counter
        // and is deliberately not the index of either alternative.
        listOf(annexCFirst, openId4VpFirst).forEach { requestJson ->
            val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = requestJson,
                verifiedOrigin = "https://verifier.example",
                selection = annexCSelection(combinationIndex = 7, documentIds = listOf("annex-c-doc")),
            )
            assertEquals(DigitalCredentialProtocols.ISO_MDOC_ANNEX_C, request.protocol)
            assertEquals(listOf("annex-c-doc"), request.selectedRegistryEntryIds)
            assertEquals("d", Json.parseToJsonElement(request.dataJson).jsonObject["deviceRequest"].toString().trim('"'))
        }

        // OpenID4VP selected, listed second and then first.
        listOf(annexCFirst to 1, openId4VpFirst to 0).forEach { (requestJson, index) ->
            val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = requestJson,
                verifiedOrigin = "https://verifier.example",
                selection = openId4VpSelection(requestIndex = index, registryEntryIds = listOf("oid4vp-entry")),
            )
            assertEquals(DigitalCredentialProtocols.OPENID4VP_UNSIGNED, request.protocol)
            assertEquals(listOf("oid4vp-entry"), request.selectedRegistryEntryIds)
        }
    }

    /** A DCQL query answered from several credentials arrives as one set; all of it is retained. */
    @Test
    fun retainsEverySelectedCredentialFromOneCredentialSet() {
        val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
            requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
            verifiedOrigin = "https://verifier.example",
            selection = AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:0;set:s;option:0",
                credentials = listOf(
                    "pid-entry" to """{"dc_request_index":0,"dcql_cred_id":"pid"}""",
                    "mdl-entry" to """{"dc_request_index":0,"dcql_cred_id":"mdl"}""",
                ),
            ),
        )

        assertEquals(listOf("pid-entry", "mdl-entry"), request.selectedRegistryEntryIds)
    }

    /**
     * Credentials attributed to two different `requests` entries are not one answerable selection.
     * Resolving them against either entry would bind a credential the user picked for the other query.
     */
    @Test
    fun rejectsASelectionSpanningTwoProtocolRequests() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:0;null",
                credentials = listOf(
                    "first-entry" to """{"dc_request_index":0}""",
                    "second-entry" to """{"dc_request_index":1}""",
                ),
            )
        }
    }

    /** An index the verifier never offered is refused rather than clamped or ignored. */
    @Test
    fun rejectsASelectedRequestIndexOutsideTheOfferedAlternatives() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
                verifiedOrigin = "https://verifier.example",
                selection = openId4VpSelection(requestIndex = 3, registryEntryIds = listOf("oid4vp-entry")),
            )
        }
    }

    /**
     * The matcher's protocol attribution and the envelope must agree. A disagreement means one of the
     * two is not describing the request the user was shown, and neither can be trusted over the other.
     */
    @Test
    fun rejectsAttributedProtocolThatDisagreesWithTheSelectedRequest() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """
                    {"requests":[
                      {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}},
                      {"protocol":"org-iso-mdoc","data":{"deviceRequest":"d"}}
                    ]}
                """.trimIndent(),
                verifiedOrigin = "https://verifier.example",
                // Annex C attribution, but request 0 is OpenID4VP.
                selection = MatcherSelectedRequest(
                    requestIndex = 0,
                    protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                    registryEntryIds = listOf("annex-c-doc"),
                ),
            )
        }
    }

    /**
     * A selected signed alternative is answered as signed. It must not fall through to the unsigned
     * sibling, which would answer a request the user never saw.
     */
    @Test
    fun acceptsASelectedSignedAlternativeInsteadOfSwitchingToTheUnsignedSibling() {
        val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
            requestJson = """
                {"requests":[
                  {"protocol":"openid4vp-v1-signed","data":{"request":"a.b.c"}},
                  {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}
                ]}
            """.trimIndent(),
            verifiedOrigin = "https://verifier.example",
            selection = openId4VpSelection(requestIndex = 0, registryEntryIds = listOf("signed-entry")),
        )
        assertEquals(DigitalCredentialProtocols.OPENID4VP_SIGNED, request.protocol)
        assertEquals("""{"request":"a.b.c"}""", request.dataJson)
        assertEquals(listOf("signed-entry"), request.selectedRegistryEntryIds)
    }

    @Test
    fun keepsTheSelectedMultisignedRequestAndOriginInEveryMatcherEncoding() {
        val jws = """{"payload":"YQ","signatures":[{"protected":"Yg","signature":"Yw"}]}"""
        val envelope = """{"request":$jws}"""
        for (data in listOf(envelope, JsonPrimitive(envelope).toString(), """{"request":${JsonPrimitive(jws)}}""")) {
            val request = AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """
                    {"requests":[
                      {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}},
                      {"protocol":"openid4vp-v1-multisigned","data":$data}
                    ]}
                """.trimIndent(),
                verifiedOrigin = "https://verifier.example",
                selection = openId4VpSelection(requestIndex = 1, registryEntryIds = listOf("multi-entry")),
            )
            assertEquals(DigitalCredentialProtocols.OPENID4VP_MULTISIGNED, request.protocol)
            assertEquals(envelope, request.dataJson)
            assertEquals("https://verifier.example", request.verifiedOrigin)
            assertEquals(listOf("multi-entry"), request.selectedRegistryEntryIds)
        }
    }

    @Test
    fun rejectsMalformedMultisignedDataWithoutSwitchingToTheUnsignedSibling() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """
                    {"requests":[
                      {"protocol":"openid4vp-v1-multisigned","data":{"request":[]}},
                      {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}
                    ]}
                """.trimIndent(),
                verifiedOrigin = "https://verifier.example",
                selection = openId4VpSelection(requestIndex = 0, registryEntryIds = listOf("multi-entry")),
            )
        }
    }

    /** Metadata that is not a JSON object, or names a non-numeric index, is malformed. */
    @Test
    fun rejectsMalformedMatcherMetadata() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:0;null",
                credentials = listOf("oid4vp-entry" to "not json"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:0;null",
                credentials = listOf("oid4vp-entry" to """{"dc_request_index":"first"}"""),
            )
        }
        // A set id naming one request while its credentials name another describes no single request.
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:1;null",
                credentials = listOf("oid4vp-entry" to """{"dc_request_index":0}"""),
            )
        }
    }

    /** An opaque selection across several alternatives fails closed rather than picking one. */
    @Test
    fun rejectsAnUnattributedSelectionWhenSeveralAlternativesAreOffered() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """
                    {"requests":[
                      {"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}},
                      {"protocol":"org-iso-mdoc","data":{"deviceRequest":"d"}}
                    ]}
                """.trimIndent(),
                verifiedOrigin = "https://verifier.example",
                selection = AndroidDigitalCredentialProvider.parseMatcherSelection(
                    credentialSetId = "",
                    credentials = listOf("opaque-entry" to ""),
                ),
            )
        }
    }

    /**
     * No malformed selection may reach `selectedRegistryEntryIds = []`.
     *
     * `Wallet.previewDigitalCredentialPresentation` reads an empty list as unrestricted DCQL
     * matching over the whole store, so a malformed matcher result must not be able to *widen* the
     * candidate set.
     */
    @Test
    fun neverTurnsAMalformedSelectionIntoAnUnrestrictedOne() {
        val malformedSelections = listOf(
            MatcherSelectedRequest(requestIndex = 0, protocol = null, registryEntryIds = emptyList()),
            MatcherSelectedRequest(requestIndex = null, protocol = null, registryEntryIds = emptyList()),
        )
        malformedSelections.forEach { selection ->
            assertFailsWith<IllegalArgumentException>("$selection produced an unrestricted request") {
                AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                    requestJson = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
                    verifiedOrigin = "https://verifier.example",
                    selection = selection,
                )
            }
        }
        // An empty selected credential set is refused where it is read, before it can become an
        // attribution-free selection.
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.parseMatcherSelection(
                credentialSetId = "req:0;null",
                credentials = emptyList(),
            )
        }
    }

    @Test
    fun rejectsAnEnvelopeThatOffersOnlyUnsupportedProtocols() {
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """
                    {"requests":[
                      {"protocol":"openid4vp-v2-multisigned","data":{"request":{}}}
                    ]}
                """.trimIndent(),
                verifiedOrigin = "https://verifier.example",
                selection = openId4VpSelection(requestIndex = 0, registryEntryIds = listOf("signed-entry")),
            )
        }
    }

    @Test
    fun rejectsEmptyOrMalformedProtocolRequests() {
        val selection = openId4VpSelection(requestIndex = 0, registryEntryIds = listOf("oid4vp-entry"))
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """{"requests":[]}""",
                verifiedOrigin = "https://verifier.example",
                selection = selection,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """{"protocol":"openid4vp-v1-unsigned","data":"secret"}""",
                verifiedOrigin = "https://verifier.example",
                selection = selection,
            )
        }
        // A protocol-less entry is malformed even when a sibling entry is servable.
        assertFailsWith<IllegalArgumentException> {
            AndroidDigitalCredentialProvider.resolveSelectedProtocolRequest(
                requestJson = """{"requests":[{"data":{"nonce":"n"}},{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}]}""",
                verifiedOrigin = "https://verifier.example",
                selection = selection,
            )
        }
    }

    @Test
    fun bindsTheNativeCallerSigningCertificateIntoTheOrigin() {
        assertTrue(nativeAppOrigin(byteArrayOf(1, 2, 3)).startsWith("android:apk-key-hash:"))
    }

    /**
     * The adapter must not canonicalize origins itself; it delegates to
     * `DcApiWallet.canonicalizePlatformOrigin`, which also feeds the mdoc session transcript. Asserted
     * through `extract`, because a private normalizer would still satisfy a helper-level test while
     * producing a transcript the verifier cannot reproduce.
     */
    @Test
    fun canonicalizesAnAllowlistedBrowserOriginThroughTheSharedProtocolRule() {
        val signature = Signature(byteArrayOf(9, 9, 9, 9))
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        val fingerprint = digest.joinToString(":") { byte -> "%02X".format(byte) }
        val intent = providerIntent(
            requestJson = """{"protocol":"openid4vp-v1-unsigned","data":{"nonce":"n"}}""",
            packageName = "id.walt.browser",
            signingInfo = signingInfo(signature),
            origin = "https://VERIFIER.example:443",
            selectedCredentialSet = selectedCredentialSetExtras(),
        )

        val browserPolicy = """{"apps":[{"type":"android","info":{"package_name":"id.walt.browser","signatures":[{"build":"release","cert_fingerprint_sha256":"$fingerprint"}]}}]}"""
        // A valid browser assertion cannot authenticate the result recipient. Robolectric lacks
        // PackageManager.hasSigningCertificate, so positive broker lineage uses the device tests.
        assertEquals("https://verifier.example", AndroidDigitalCredentialProvider.parse(intent, browserPolicy).request.verifiedOrigin)
        val broker = "example.broker"
        val trusted = mapOf(broker to setOf(fingerprint))
        intent.action = RegistryManager.ACTION_GET_CREDENTIAL
        Robolectric.buildActivity(Activity::class.java, intent).setup().use { controller ->
            val activity = controller.get()
            fun extract() = AndroidDigitalCredentialProvider.extract(activity, trusted, browserPolicy)
            assertFailsWith<SecurityException> { extract() }
            shadowOf(activity).setCallingPackage("untrusted.app")
            assertFailsWith<SecurityException> { extract() }
            shadowOf(activity).setCallingPackage(broker)
            activity.intent.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            assertFailsWith<SecurityException> { extract() }
        }
    }

    /**
     * Each matcher's emission is read on its own terms, and an id in neither shape is passed through
     * untouched. The AndroidX matcher registers whatever entry id the wallet gave it - here a UUID -
     * which must not be reinterpreted as a composite.
     */
    @Test
    fun readsEachMatcherIdOnItsOwnTermsAndLeavesOpaqueIdsAlone() {
        assertEquals(
            MatcherCredentialSelection(
                registryEntryId = "annex-c-doc",
                requestIndex = null,
                protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
            ),
            AndroidDigitalCredentialProvider.parseMatcherCredentialId(
                credentialId = "3 org-iso-mdoc annex-c-doc",
                metadata = "",
            ),
        )
        assertEquals(
            MatcherCredentialSelection(registryEntryId = "opaque-entry", requestIndex = 2),
            AndroidDigitalCredentialProvider.parseMatcherCredentialId(
                credentialId = "opaque-entry",
                metadata = """{"dc_request_index":2,"dcql_cred_id":"pid"}""",
            ),
        )
        // Space-separated but not the Annex C shape: no leading integer, and no protocol.
        assertEquals(
            MatcherCredentialSelection(registryEntryId = "not a recognized-envelope"),
            AndroidDigitalCredentialProvider.parseMatcherCredentialId(
                credentialId = "not a recognized-envelope",
                metadata = "",
            ),
        )
    }

    /**
     * A selection as the AndroidX OpenID4VP matcher emits it: the registry entry id in `credentialId`,
     * the `requests` index in `metadata.dc_request_index`, and a corroborating `credentialSetId`.
     */
    private fun openId4VpSelection(
        requestIndex: Int,
        registryEntryIds: List<String>,
    ): MatcherSelectedRequest = AndroidDigitalCredentialProvider.parseMatcherSelection(
        credentialSetId = "req:$requestIndex;null",
        credentials = registryEntryIds.map { entryId ->
            entryId to """{"dc_request_index":$requestIndex,"dcql_cred_id":"$entryId"}"""
        },
    )

    /**
     * A selection as multipaz's `identitycredentialmatcher.wasm` emits it: `"<n> <protocol>"` as the
     * set id and `"<n> <protocol> <documentId>"` per credential, where `n` is a combination counter
     * over the matcher's own candidate paths and carries no `requests` attribution.
     */
    private fun annexCSelection(
        combinationIndex: Int,
        documentIds: List<String>,
    ): MatcherSelectedRequest {
        val protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C
        return AndroidDigitalCredentialProvider.parseMatcherSelection(
            credentialSetId = "$combinationIndex $protocol",
            credentials = documentIds.map { documentId ->
                "$combinationIndex $protocol $documentId" to ""
            },
        )
    }
}
