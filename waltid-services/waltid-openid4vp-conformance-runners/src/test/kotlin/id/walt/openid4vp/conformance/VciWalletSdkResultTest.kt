package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.INVOCATION_HEADER
import id.walt.openid4vp.conformance.adapter.VciWalletReceipt
import id.walt.openid4vp.conformance.adapter.completeSessionIssuance
import id.walt.openid4vp.conformance.adapter.observedIssuanceOutcome
import id.walt.wallet2.handlers.WalletDeferredCredential
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceError
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import id.waltid.openid4vci.wallet.metadata.AuthorizationServerIssuerMismatchException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal fun HttpRequestData.storedReceipt() =
    Json.encodeToString<VciWalletReceipt>(VciWalletReceipt.Stored(requireNotNull(headers[INVOCATION_HEADER]), 1))

class VciWalletSdkResultTest {
    private val invocation = "this-call"

    @Test
    fun realDiscoveryMismatchIsPreservedButUnrelatedExceptionsRemainErrors() = runTest {
        HttpClient(MockEngine {
            respond("""{"issuer":"https://wrong.example","authorization_endpoint":"https://wrong.example/authorize",
                "token_endpoint":"https://wrong.example/token","response_types_supported":["code"]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }.use { client ->
            val failure = assertFailsWith<AuthorizationServerIssuerMismatchException> {
                IssuerMetadataResolver(client).resolveAuthorizationServerMetadataDetailed("https://issuer.example")
            }
            assertEquals(VciWalletReceipt.Rejected(invocation, WalletIssuanceErrorCode.ISSUER_METADATA),
                VciWalletReceipt.fromFailure(invocation, failure))
        }
        for (failure in listOf(java.io.IOException("network failed"),
            IllegalArgumentException("Authorization server metadata issuer does not match the selected server"))) {
            assertNull(VciWalletReceipt.fromFailure(invocation, failure))
        }
    }

    @Test
    fun incompleteOrUnrelatedDeferredProgressCannotCompleteAnSdkSession() = runTest {
        val initial = WalletIssuanceOutcome.Deferred("session", listOf("earlier"),
            listOf(WalletDeferredCredential("next", "config", 0)))
        for (resume in listOf(
            initial.copy(credentials = emptyList()),
            WalletIssuanceOutcome.Stored("session", emptyList()),
            WalletIssuanceOutcome.Stored("other", listOf("unrelated")),
        )) {
            assertNull(completeSessionIssuance(initial, 1000) { resume })
        }
        assertNull(VciWalletReceipt.from(invocation, WalletIssuanceOutcome.Stored("session", listOf("one", " "))))
        assertNull(VciWalletReceipt.from(invocation, WalletIssuanceOutcome.Stored("session", listOf("one", "one")), 2))
    }

    @Test
    fun storageRequiresTheCurrentInvocationCompleteCountAndExactSuccessStatus() = runTest {
        val receipt = Json.encodeToString<VciWalletReceipt>(VciWalletReceipt.Stored(invocation, 2))
        for ((status, body) in listOf(
            HttpStatusCode.MultiStatus to receipt,
            HttpStatusCode.Accepted to receipt,
            HttpStatusCode.OK to receipt.replace(invocation, "other"),
            HttpStatusCode.OK to Json.encodeToString<VciWalletReceipt>(VciWalletReceipt.Stored(invocation, 1)),
            HttpStatusCode.OK to receipt.dropLast(1) + ""","failure":"CANARY"}""",
        )) {
            HttpClient(MockEngine { respond(body, status) }).use { client ->
                assertEquals("ERROR", observedIssuanceOutcome(client.get("https://adapter.example/credential-offer"),
                    invocation, batch = true, sdkSession = false))
            }
        }
    }

    @Test
    fun sdkCallbackRejectionSurvivesTransportButAnAdapterFailureDoesNot() = runTest {
        val outcome = WalletIssuanceOutcome.Failed("session",
            WalletIssuanceError(WalletIssuanceErrorCode.INVALID_CALLBACK, "private error text"))
        val body = Json.encodeToString(VciWalletReceipt.from(invocation, outcome))
        for ((status, payload, expected) in listOf(
            Triple(HttpStatusCode.BadRequest, body, "INVALID_CALLBACK"),
            Triple(HttpStatusCode.InternalServerError, body, "ERROR"),
            Triple(HttpStatusCode.BadRequest, "redirect failed before callback", "ERROR"),
            Triple(HttpStatusCode.OK, body, "ERROR"),
            Triple(HttpStatusCode.OK, Json.encodeToString(VciWalletReceipt.from(invocation, WalletIssuanceOutcome.Stored("session", listOf("cred")))), "STORED"),
        )) {
            HttpClient(MockEngine { respond(payload, status) }).use { client ->
                assertEquals(expected, observedIssuanceOutcome(client.get("https://adapter.example/issuance-session"),
                    invocation, batch = false, sdkSession = true))
            }
        }
    }
}
