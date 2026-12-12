package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.VciWalletSdkResult
import id.walt.openid4vp.conformance.adapter.observedSdkIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceError
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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

class VciWalletSdkResultTest {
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
            assertEquals(VciWalletSdkResult("REJECTED", "ISSUER_METADATA"), VciWalletSdkResult.fromFailure(failure))
        }
        for (failure in listOf(java.io.IOException("network failed"),
            IllegalArgumentException("Authorization server metadata issuer does not match the selected server"))) {
            assertEquals(VciWalletSdkResult("ERROR"), VciWalletSdkResult.fromFailure(failure))
        }
    }

    @Test
    fun sdkCallbackRejectionSurvivesTransportButAnAdapterFailureDoesNot() = runTest {
        val outcome = WalletIssuanceOutcome.Failed("session",
            WalletIssuanceError(WalletIssuanceErrorCode.INVALID_CALLBACK, "private error text"))
        val body = Json.encodeToString(VciWalletSdkResult.from(outcome))
        for ((status, payload, expected) in listOf(
            Triple(HttpStatusCode.BadRequest, body, "INVALID_CALLBACK"),
            Triple(HttpStatusCode.InternalServerError, body, "ERROR"),
            Triple(HttpStatusCode.BadRequest, "redirect failed before callback", "ERROR"),
            Triple(HttpStatusCode.OK, body, "ERROR"),
            Triple(HttpStatusCode.OK, Json.encodeToString(VciWalletSdkResult.from(WalletIssuanceOutcome.Stored("session", listOf("cred")))), "STORED"),
        )) {
            HttpClient(MockEngine { respond(payload, status) }).use { client ->
                assertEquals(expected, observedSdkIssuanceOutcome(client.get("https://adapter.example/issuance-session")))
            }
        }
    }
}
