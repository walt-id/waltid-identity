package id.walt.verifier2.handlers.vpresponse

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier2.data.Verifier2SessionUpdate
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.VerificationSessionUsage
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.CleartextDirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.DcApiJsonDirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.DirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.EncryptedResponseStringDirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.ErrorResponseDirectPost
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.handleDirectPost
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.parseHttpRequestToDirectPostResponse
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@OptIn(ExperimentalSerializationApi::class)
class Verifier2VPDirectPostHandlerParseTest {

    private fun parse(contentType: ContentType, body: String): DirectPostResponse {
        var parsedOut: DirectPostResponse? = null

        testApplication {
            application {
                routing {
                    post("/test") {
                        parsedOut = call.parseHttpRequestToDirectPostResponse()
                        call.respond("ok")
                    }
                }
            }
            val response = client.post("/test") {
                contentType(contentType)
                setBody(body)
            }
            check(response.status.value == 200) { "setup call failed: ${response.status}" }
        }

        return parsedOut ?: error("parseHttpRequestToDirectPostResponse did not return")
    }

    @Test
    fun urlEncoded_errorOnly_parsesToErrorResponseDirectPost() {
        val body = "error=access_denied&error_description=User+denied&state=abc123"
        val parsed = parse(ContentType.Application.FormUrlEncoded, body)

        val errorResponse = assertIs<ErrorResponseDirectPost>(parsed)
        assertEquals("access_denied", errorResponse.error)
        assertEquals("User denied", errorResponse.errorDescription)
        assertEquals("abc123", errorResponse.state)
    }

    @Test
    fun urlEncoded_errorWithoutState_producesErrorResponseWithNullState() {
        val parsed = parse(ContentType.Application.FormUrlEncoded, "error=access_denied")
        val errorResponse = assertIs<ErrorResponseDirectPost>(parsed)
        assertEquals("access_denied", errorResponse.error)
        assertEquals(null, errorResponse.errorDescription)
        assertEquals(null, errorResponse.state)
    }

    @Test
    fun urlEncoded_vpTokenBody_stillRoutesToCleartextVariant() {
        val parsed = parse(
            ContentType.Application.FormUrlEncoded,
            "vp_token=%7B%22pid%22%3A%5B%22ey...%22%5D%7D&state=abc",
        )
        val cleartext = assertIs<CleartextDirectPostResponse>(parsed)
        assertEquals("abc", cleartext.state)
    }

    @Test
    fun urlEncoded_responseBody_stillRoutesToEncryptedVariant() {
        val parsed = parse(ContentType.Application.FormUrlEncoded, "response=eyAbc")
        assertIs<EncryptedResponseStringDirectPostResponse>(parsed)
    }

    @Test
    fun urlEncoded_emptyBody_stillThrows() {
        assertFails {
            parse(ContentType.Application.FormUrlEncoded, "")
        }
    }

    @Test
    fun json_withErrorField_routesToErrorResponseDirectPost() {
        val body = """{"error":"access_denied","error_description":"User denied","state":"abc"}"""
        val parsed = parse(ContentType.Application.Json, body)
        val errorResponse = assertIs<ErrorResponseDirectPost>(parsed)
        assertEquals("access_denied", errorResponse.error)
        assertEquals("abc", errorResponse.state)
    }

    @Test
    fun json_withoutErrorField_routesToDcApiJson() {
        val body = """{"data":{"vp_token":{"pid":[]}}}"""
        val parsed = parse(ContentType.Application.Json, body)
        assertIs<DcApiJsonDirectPostResponse>(parsed)
    }

    @Test
    fun urlEncoded_parsingRoundTrip_spaceEncoding() {
        // Sanity check that `%20` and `+` both decode to space — the parser must preserve
        // error_description exactly as the wallet sent it.
        val params = "error=server_error&error_description=Internal%20server%20problem".parseUrlEncodedParameters()
        assertEquals("Internal server problem", params["error_description"])
    }

    @Test
    fun walletErrorResponse_missingExpectedState_isRejected() = kotlinx.coroutines.test.runTest {
        val session = directPostSession(expectedState = "expected-state")

        assertFailsWith<Throwable> {
            session.handleWalletError(state = null)
        }
    }

    @Test
    fun strictModeMakesAWalletErrorFinalWithoutReplacingTheOutcomeOnRetry() = kotlinx.coroutines.test.runTest {
        val session = directPostSession("expected-state").copy(
            setup = CrossDeviceFlowSetup(core = GeneralFlowConfig(sessionUsage = VerificationSessionUsage.SINGLE_ATTEMPT)),
        )
        session.handleWalletError(state = "expected-state")
        val previousId = session.presentationId
        val previousFailure = session.failure
        assertFailsWith<IllegalArgumentException> { session.handleWalletError(state = "expected-state", error = "invalid_request") }
        assertEquals(previousId, session.presentationId)
        assertEquals(previousFailure, session.failure)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
    }

    @Test
    fun walletErrorResponse_matchingState_recordsStructuredFailure() = kotlinx.coroutines.test.runTest {
        val session = directPostSession(expectedState = "expected-state")
        val events = session.handleWalletError(state = "expected-state")

        assertEquals(listOf(SessionEvent.wallet_error_response_received), events)
        assertNotNull(session.presentationId)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
        assertEquals("Wallet returned OID4VP error: access_denied", session.statusReason)

        val failure = assertIs<SessionFailure.WalletErrorResponse>(assertNotNull(session.failure))
        assertEquals("access_denied", failure.error)
        assertEquals("User denied", failure.errorDescription)
        assertEquals("expected-state", failure.state)
    }

    @Test
    fun plainWalletErrorOnEncryptedRequest_returnsErrorRedirectWhenConfigured() = runTest {
        val session = directPostSession(
            expectedState = "expected-state",
            responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT,
            redirects = Verification2Session.VerificationSessionRedirects(
                errorRedirectUri = Url("https://verifier.example/error"),
            ),
        )

        val result = session.handleWalletErrorWithResponse(state = "expected-state")

        assertEquals(mapOf("redirect_uri" to "https://verifier.example/error"), result.response)
        assertEquals(listOf(SessionEvent.wallet_error_response_received), result.events)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
    }

    @Test
    fun walletErrorResponse_afterFinishedAttempt_recordsANewAttempt() = runTest {
        for (reattemptable in listOf(false, true)) {
            for (previousStatus in listOf(
                Verification2Session.VerificationSessionStatus.FAILED,
                Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            )) {
                if (!reattemptable && previousStatus == Verification2Session.VerificationSessionStatus.SUCCESSFUL) continue
                val session = directPostSession("expected-state").copy(
                    reattemptable = reattemptable,
                    status = previousStatus,
                    presentationId = "previous-presentation",
                    responseCode = "previous-response",
                    presentedCredentials = emptyMap(),
                )

                // A wallet error is the next attempt after either a retryable failure or reusable success.
                val events = session.handleWalletError(state = "expected-state")
                assertEquals(listOf(SessionEvent.wallet_error_response_received), events)
                assertNotEquals("previous-presentation", assertNotNull(session.presentationId))
                assertEquals(null, session.responseCode)
                assertEquals(null, session.presentedCredentials)
                assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
                val firstId = session.presentationId

                // A second POST with a different error replaces the previous attempt's outcome and ID.
                val nextEvents = session.handleWalletError(state = "expected-state", error = "invalid_request")
                assertEquals(listOf(SessionEvent.wallet_error_response_received), nextEvents)
                assertNotEquals(firstId, assertNotNull(session.presentationId))
                val failure = assertIs<SessionFailure.WalletErrorResponse>(assertNotNull(session.failure))
                assertEquals("invalid_request", failure.error)
            }
        }
    }

    @Test
    fun walletErrorResponse_afterSingleUseSuccess_keepsTheConsumedOutcome() = runTest {
        val session = directPostSession("expected-state").copy(
            reattemptable = false,
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            presentationId = "successful-presentation",
        )
        assertFailsWith<IllegalArgumentException> { session.handleWalletError(state = "expected-state") }
        assertEquals("successful-presentation", session.presentationId)
        assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, session.status)
        assertEquals(null, session.failure)
    }

    @Test
    fun walletErrorResponse_onReusableSuccessfulSession_recordsWalletError() = runTest {
        val session = directPostSession("expected-state").copy(
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
        )
        val events = session.handleWalletError(state = "expected-state")
        assertEquals(listOf(SessionEvent.wallet_error_response_received), events)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
        assertIs<SessionFailure.WalletErrorResponse>(session.failure)
        assertNotNull(session.presentationId)
    }

    @Test
    fun walletErrorResponse_onTerminalSession_stillRequiresMatchingState() = kotlinx.coroutines.test.runTest {
        val session = directPostSession(expectedState = "expected-state").apply {
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL
        }

        assertFailsWith<Throwable> {
            session.handleWalletError(state = "wrong-state")
        }

        assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, session.status)
        assertEquals(null, session.failure, "invalid replay must not attach failure to terminal session")
    }

    @Test
    fun `ID token validation failure carries the attempt id on every callback`() = runTest {
        val original = directPostSession("expected-state")
        val session = original.copy(authorizationRequest = original.authorizationRequest.copy(
            responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid",
            idTokenType = "subject_signed",
        ))
        val events = mutableListOf<Pair<SessionEvent, String?>>()
        assertFailsWith<Verifier2VPDirectPostHandler.PresentationRejectionException> {
            handleDirectPost(
                verificationSession = session,
                responseData = CleartextDirectPostResponse("{}", "expected-state"),
                updateSessionCallback = { current, event, block ->
                    current.block()
                    val payload = Verifier2SessionUpdate(current.id, event, current).toKtorSessionUpdate()
                    events += event to payload.session["presentationId"]?.jsonPrimitive?.content
                },
                failSessionCallback = { current, event, update ->
                    update(current, event) { status = Verification2Session.VerificationSessionStatus.FAILED }
                },
            )
        }
        assertEquals(listOf(
            SessionEvent.attempted_presentation,
            SessionEvent.presentation_validation_available,
            SessionEvent.presentation_validation_failed,
        ), events.map { it.first })
        val presentationId = assertNotNull(session.presentationId)
        assertEquals(setOf(presentationId), events.map { it.second }.toSet())
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
    }

    @Test
    fun walletErrorsPublishTheAccountingIdOfEachAcceptedAttempt() = runTest {
        val session = directPostSession("expected-state").copy(reattemptable = true)
        val publishedIds = mutableListOf<String>()
        val accountingIds = listOf("first-attempt", "second-attempt")

        for (accountingId in accountingIds) {
            handleDirectPost(
                verificationSession = session,
                responseData = ErrorResponseDirectPost("access_denied", null, "expected-state"),
                presentationId = accountingId,
                updateSessionCallback = { current, event, update ->
                    current.update()
                    assertEquals(SessionEvent.wallet_error_response_received, event)
                    publishedIds += assertNotNull(current.presentationId)
                },
                failSessionCallback = { _, _, _ -> error("Unexpected processing failure") },
            )
        }
        assertEquals(accountingIds, publishedIds)
    }

    @Test
    fun `ID token validation failure keeps the validator's reason`() = runTest {
        // The nonce is checked before the signature, so a well-formed but unsigned token reaches it.
        val session = idTokenSession(nonce = "nonce", clientId = "client")
        val idToken = unsignedIdToken(nonce = "wrong-nonce", audience = "client")

        val rejection = assertFailsWith<Verifier2VPDirectPostHandler.PresentationRejectionException> {
            session.directPostWithIdToken(idToken)
        }

        val expected = "Self-Issued ID Token validation failed: id_token 'nonce' does not match the request nonce"
        assertEquals(expected, rejection.message)
        assertEquals(expected, session.failure!!.reason)
    }

    @Test
    fun `an unexpected failure during ID token validation is reported without its detail`() = runTest {
        // No request nonce: the handler fails before the validator runs, with an exception that is
        // not the validator's own, so its message must not reach the wallet.
        val session = idTokenSession(nonce = null, clientId = "client")
        val idToken = unsignedIdToken(nonce = "nonce", audience = "client")

        val rejection = assertFailsWith<Verifier2VPDirectPostHandler.PresentationRejectionException> {
            session.directPostWithIdToken(idToken)
        }

        assertEquals("Self-Issued ID Token validation failed", rejection.message)
        assertEquals("Self-Issued ID Token validation failed", session.failure!!.reason)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
    }

    @Test
    fun `invalid ID token JSON leaves a fixed reason on the public session`() = runTest {
        val session = idTokenSession("nonce", "client")
        val parts = unsignedIdToken("nonce", "client").split('.')
        val invalidPayload = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode("""{"claim":"sample-claim",""".encodeToByteArray())
        assertFailsWith<Verifier2VPDirectPostHandler.PresentationRejectionException> {
            session.directPostWithIdToken("${parts.first()}.$invalidPayload.${parts.last()}")
        }
        assertEquals("Self-Issued ID Token validation failed: id_token has an invalid JSON payload", session.publicView().failure?.reason)
    }

    private fun idTokenSession(nonce: String?, clientId: String): Verification2Session {
        val original = directPostSession("expected-state")
        return original.copy(authorizationRequest = original.authorizationRequest.copy(
            responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid",
            idTokenType = "subject_signed",
            nonce = nonce,
            clientId = clientId,
        ))
    }

    private fun unsignedIdToken(nonce: String, audience: String): String {
        val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        fun encode(json: String) = base64Url.encode(json.encodeToByteArray())
        val subject = "urn:ietf:params:oauth:jwk-thumbprint:sha-256:unused"
        val exp = kotlin.time.Clock.System.now().epochSeconds + 300
        val header = encode("""{"alg":"ES256"}""")
        val payload = encode(
            """{"iss":"$subject","sub":"$subject","aud":"$audience","nonce":"$nonce","exp":$exp}"""
        )
        // An ES256 signature of the right length (64 bytes) that is never verified.
        return "$header.$payload.${base64Url.encode(ByteArray(64))}"
    }

    private suspend fun Verification2Session.directPostWithIdToken(idToken: String) = handleDirectPost(
        verificationSession = this,
        responseData = CleartextDirectPostResponse("{}", "expected-state", idToken = idToken),
        updateSessionCallback = { current, _, block -> current.block() },
        failSessionCallback = { current, event, update ->
            update(current, event) { status = Verification2Session.VerificationSessionStatus.FAILED }
        },
    )

    private fun directPostSession(
        expectedState: String,
        redirects: Verification2Session.VerificationSessionRedirects? = null,
        responseMode: OpenID4VPResponseMode = OpenID4VPResponseMode.DIRECT_POST,
    ) = Verification2Session(
        setup = CrossDeviceFlowSetup.EXAMPLE_SDJWT_PID,
        status = Verification2Session.VerificationSessionStatus.ACTIVE,
        authorizationRequest = AuthorizationRequest(
            state = expectedState,
            responseMode = responseMode,
            responseUri = "https://verifier.example/response",
        ),
        authorizationRequestUrl = null,
        requestMode = Verification2Session.RequestMode.REQUEST_URI,
        redirects = redirects,
    )

    private data class WalletErrorHandleResult(
        val response: Map<String, String>,
        val events: List<SessionEvent>,
    )

    private suspend fun Verification2Session.handleWalletError(
        state: String?,
        error: String = "access_denied",
        errorDescription: String? = "User denied",
    ): List<SessionEvent> = handleWalletErrorWithResponse(state, error, errorDescription).events

    private suspend fun Verification2Session.handleWalletErrorWithResponse(
        state: String?,
        error: String = "access_denied",
        errorDescription: String? = "User denied",
    ): WalletErrorHandleResult {
        val events = mutableListOf<SessionEvent>()
        val response = handleDirectPost(
            verificationSession = this,
            responseData = ErrorResponseDirectPost(
                error = error,
                errorDescription = errorDescription,
                state = state,
            ),
            updateSessionCallback = { session, event, block ->
                events += event
                session.block()
            },
            failSessionCallback = { session, event, updateSession ->
                session.status = Verification2Session.VerificationSessionStatus.FAILED
                updateSession(session, event) {}
            },
        )
        return WalletErrorHandleResult(response = response, events = events)
    }
}
