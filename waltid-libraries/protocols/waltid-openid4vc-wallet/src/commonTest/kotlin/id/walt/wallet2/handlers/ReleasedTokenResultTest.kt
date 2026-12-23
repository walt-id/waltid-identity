package id.walt.wallet2.handlers

import id.walt.errors.ClientRequestException
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.waltid.openid4vci.wallet.token.TokenRequestException
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReleasedTokenResultTest {
    @Test
    fun detailRequestsCannotFallBackToScopeWhenTheGrantIsMissing() = runTest {
        val wallet = batchTestFixture(true).wallet
        var tokenCalls = 0
        batchTestClient(token = {
            tokenCalls++
            """{"access_token":"access","token_type":"Bearer","scope":"identity"}"""
        }, credential = { error("No credential request") }).use { http ->
            val pre = RequestTokenRequest(Url("$BATCH_TEST_ISSUER/token"), "pre-code",
                credentialIssuer = BATCH_TEST_ISSUER, credentialConfigurationIds = listOf("identity"))
            assertFailsWith<TokenRequestException> { WalletIssuanceHandler.requestTokenDetailed(wallet, pre, httpClient = http) }
            val auth = ExchangeCodeRequest("code", BATCH_TEST_ISSUER, wallet.launchVerifier(http))
            assertFailsWith<TokenRequestException> { WalletIssuanceHandler.exchangeCodeDetailed(wallet, auth, httpClient = http) }
            assertFailsWith<ClientRequestException> { WalletIssuanceHandler.exchangeCodeDetailed(wallet, auth, httpClient = http) }
            assertEquals(2, tokenCalls)
        }
    }

    @Test
    fun explicitDetailsUseOnlyTheKnownIssuerAndPreserveUnrelatedDetails() = runTest {
        val wallet = batchTestFixture(true).wallet
        val credential = AuthorizationDetail("openid_credential", "identity")
        val unrelated = AuthorizationDetail("other", "other", locations = listOf("https://other.example"))
        val located = credential.copy(locations = listOf(BATCH_TEST_ISSUER))
        val request = RequestTokenRequest(Url("$BATCH_TEST_ISSUER/token"), "pre-code", credentialIssuer = BATCH_TEST_ISSUER,
            authorizationDetails = listOf(credential, unrelated))
        for (declared in listOf(false, true)) {
            val metadata = if (declared) batchTestMetadata().replaceFirst("{", """{"authorization_servers":["$BATCH_TEST_ISSUER"],""")
                else batchTestMetadata()
            val sent = mutableListOf<List<AuthorizationDetail>>()
            batchTestClient(metadata = metadata, token = {
                sent += Json.decodeFromString<List<AuthorizationDetail>>(requireNotNull(it["authorization_details"]))
                BATCH_TEST_TOKEN
            }, credential = { error("No credential request") }).use { http ->
                suspend fun exchange(input: RequestTokenRequest) = WalletIssuanceHandler.requestTokenDetailed(wallet, input, httpClient = http)
                exchange(request)
                exchange(request.copy(authorizationDetails = listOf(located)))
                exchange(request.copy(credentialIssuer = null))
                assertFailsWith<ClientRequestException> {
                    exchange(request.copy(authorizationDetails = listOf(credential, credential.copy(locations = unrelated.locations))))
                }
                assertEquals(listOf(listOf(if (declared) located else credential, unrelated), listOf(located),
                    listOf(credential, unrelated)), sent)
            }
        }
    }

    @Test
    fun bothGrantsKeepReleasedResponsesFixedAndExposeGrantsOnlyThroughDetailedApis() = runTest {
        val wallet = batchTestFixture(true).wallet
        val json = Json { encodeDefaults = true }
        var tokenCalls = 0
        val http = batchTestClient(token = {
            tokenCalls++
            """{"access_token":"access","expires_in":60,"token_type":"Bearer","scope":"identity",
              "authorization_details":[{"type":"openid_credential","credential_configuration_id":"identity",
              "credential_identifiers":["dataset-a","dataset-b"]}]}"""
        }, credential = { error("Token exchange must not request a credential") })
        try {
            val preAuthorized = RequestTokenRequest(Url("$BATCH_TEST_ISSUER/token"), "pre-code",
                credentialIssuer = BATCH_TEST_ISSUER, credentialConfigurationIds = listOf("identity"))
            suspend fun authorized() = ExchangeCodeRequest("code", BATCH_TEST_ISSUER, wallet.launchVerifier(http))
            for (authCode in listOf(false, true)) {
                val released = if (authCode) WalletIssuanceHandler.exchangeCode(wallet, authorized(), httpClient = http)
                    else WalletIssuanceHandler.requestToken(wallet, preAuthorized, httpClient = http)
                assertEquals(RequestTokenResult("access", 60, "Bearer"), released)
                assertEquals(setOf("accessToken", "expiresIn", "tokenType"),
                    json.parseToJsonElement(json.encodeToString(released)).jsonObject.keys)
                val detailed = if (authCode) WalletIssuanceHandler.exchangeCodeDetailed(wallet, authorized(), httpClient = http)
                    else WalletIssuanceHandler.requestTokenDetailed(wallet, preAuthorized, httpClient = http)
                assertEquals(released, detailed.toReleasedResult())
                assertEquals("identity", detailed.scope)
                assertEquals(listOf("dataset-a", "dataset-b"), detailed.authorizationDetails?.single()?.credentialIdentifiers)
            }
            assertEquals(4, tokenCalls)
        } finally {
            http.close()
        }
    }
}
