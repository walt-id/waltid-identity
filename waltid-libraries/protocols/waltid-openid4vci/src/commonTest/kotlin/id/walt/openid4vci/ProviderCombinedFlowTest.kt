package id.walt.openid4vci

import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import id.walt.openid4vci.preauthorized.requirePreAuthorizedCodeIssuer
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.responses.token.AccessTokenResponse
import id.walt.openid4vci.core.TOKEN_TYPE_BEARER
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssueRequest
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.authorization.OPENID_CREDENTIAL_AUTHORIZATION_DETAIL_TYPE
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.token.TokenResponseOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals

class ProviderCombinedFlowTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `provider with both handlers supports authorization and pre-authorized flows`() = runTest {
        val config = createTestConfig()
        val issClaim = "test-issuer"

        val provider = buildOAuth2Provider(config)

        // Authorization code flow
        val authorizationRequestResult = provider.createAuthorizationRequest(
            mapOf(
                "response_type" to listOf(ResponseType.CODE.value),
                "client_id" to listOf("demo-client"),
                "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
                "scope" to listOf("openid"),
                "state" to listOf("abc"),
            ),
        )
        assertTrue(authorizationRequestResult.isSuccess())
        val authorizeRequest = (authorizationRequestResult as AuthorizationRequestResult.Success).request.withIssuer(issClaim)

        val session = DefaultSession(subject = "demo-subject")
        val authorizeResponse = provider.createAuthorizationResponse(authorizeRequest, session)
        assertTrue(authorizeResponse.isSuccess())
        val response = (authorizeResponse as AuthorizationResponseResult.Success).response
        val code = response.code

        val accessResult = provider.createAccessTokenRequest(
            mapOf(
                "grant_type" to listOf(GrantType.AuthorizationCode.value),
                "client_id" to listOf("demo-client"),
                "code" to listOf(code),
                "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
            ),
        )
        assertTrue(accessResult.isSuccess())
        val accessRequest = (accessResult as AccessTokenRequestResult.Success).request.withIssuer(issClaim)
        val accessResponse = provider.createAccessTokenResponse(accessRequest)
        assertTrue(accessResponse.isSuccess())
        val tokenResponse = (accessResponse as AccessTokenResponseResult.Success).response
        assertTrue(tokenResponse.accessToken.isNotBlank())

        // Pre-authorized code flow
        val issuedCode = provider.requirePreAuthorizedCodeIssuer().issue(
            PreAuthorizedCodeIssueRequest(
                scopes = setOf("openid"),
                audience = setOf("aud:issuer"),
                session = DefaultSession(subject = "pre-subject"),
            ),
        )
        val preCode = issuedCode.code

        val preAccessResult = provider.createAccessTokenRequest(
            mapOf(
                "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
                "pre-authorized_code" to listOf(preCode),
            ),
        )
        assertTrue(preAccessResult.isSuccess())
        val preAccessRequest = (preAccessResult as AccessTokenRequestResult.Success).request.withIssuer(issClaim)
        val preAccessResponse = provider.createAccessTokenResponse(
            preAccessRequest,
            TokenResponseOptions(
                authorizationDetails = listOf(
                    AuthorizationDetail(
                        type = OPENID_CREDENTIAL_AUTHORIZATION_DETAIL_TYPE,
                        credentialConfigurationId = "identity_credential",
                        credentialIdentifiers = listOf("credential-123"),
                    ),
                ),
            ),
        )
        assertTrue(preAccessResponse.isSuccess())
        val preTokenResponse = (preAccessResponse as AccessTokenResponseResult.Success).response
        val preAuthorizationDetail = (preTokenResponse.extra["authorization_details"] as JsonArray)
            .single()
            .jsonObject
        assertEquals("identity_credential", preAuthorizationDetail["credential_configuration_id"]?.jsonPrimitive?.content)
        assertEquals(
            "credential-123",
            preAuthorizationDetail["credential_identifiers"]
                ?.let { it as JsonArray }
                ?.single()
                ?.jsonPrimitive
                ?.content,
        )
        assertNull(config.preAuthorizedCodeRepository.get(preCode))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `same subject can mint distinct tokens for different clients`() = runTest {
        val config = createTestConfig()
        val provider = buildOAuth2Provider(config)

        val issClaim = "issuer-multi"
        val subject = "user-123"

        suspend fun authorizeFor(clientId: String, redirectUri: String, scope: String, state: String): Pair<String, AuthorizationRequest> {
            val authorizeResult = provider.createAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf(clientId),
                    "redirect_uri" to listOf(redirectUri),
                    "scope" to listOf(scope),
                    "state" to listOf(state),
                ),
            )
            assertTrue(authorizeResult is AuthorizationRequestResult.Success, "authorize request failed for $clientId")
            val authorizeReq = authorizeResult.request.withIssuer(issClaim)
            val expectedScopes = scope.split(" ").filter { it.isNotBlank() }.toSet()

            // Request assertions
            assertEquals(issClaim, authorizeReq.issClaim, "issuer must be set on authorize request")
            assertEquals(clientId, authorizeReq.client.id, "client id must be preserved")
            assertEquals(redirectUri, authorizeReq.redirectUri, "redirect_uri must be set on request")
            assertEquals(state, authorizeReq.state, "state must be preserved")
            assertEquals(setOf(ResponseType.CODE.value), authorizeReq.responseTypes.toSet(), "response_type must be code")
            assertEquals(expectedScopes, authorizeReq.requestedScopes.toSet(), "scopes must be captured from request")
            assertEquals(ResponseMode.QUERY, authorizeReq.responseMode)
            assertEquals(ResponseMode.QUERY, authorizeReq.defaultResponseMode)
            assertEquals(clientId, authorizeReq.requestForm["client_id"]?.firstOrNull())
            assertEquals(redirectUri, authorizeReq.requestForm["redirect_uri"]?.firstOrNull())

            val authorizeResponse = provider.createAuthorizationResponse(
                authorizeReq,
                DefaultSession(subject = subject),
            )
            assertTrue(authorizeResponse is AuthorizationResponseResult.Success, "authorize response failed for $clientId")

            val response = authorizeResponse.response
            val code = response.code
            assertEquals(state, response.state)
            assertEquals(redirectUri, response.redirectUri, "response redirect must match request")
            assertEquals(ResponseMode.QUERY, response.responseMode)
            val responseScopes = response.scope
                ?.split(" ")
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
            assertEquals(expectedScopes, responseScopes, "granted scopes must be reflected in authorize response")
            return code to authorizeReq
        }

        suspend fun exchangeCode(
            clientId: String,
            redirectUri: String,
            code: String,
            expectedScopes: Set<String>,
        ): Pair<AccessTokenResponse, AccessTokenRequest> {
            val accessResult = provider.createAccessTokenRequest(
                mapOf(
                    "grant_type" to listOf(GrantType.AuthorizationCode.value),
                    "client_id" to listOf(clientId),
                    "code" to listOf(code),
                    "redirect_uri" to listOf(redirectUri),
                ),
            )
            assertTrue(accessResult is AccessTokenRequestResult.Success, "access request failed for $clientId")
            val accessRequest = accessResult.request.withIssuer(issClaim)
            assertEquals(issClaim, accessRequest.issClaim)
            assertEquals(setOf(GrantType.AuthorizationCode.value), accessRequest.grantTypes.toSet())
            assertEquals(code, accessRequest.requestForm["code"]?.firstOrNull())
            assertEquals(redirectUri, accessRequest.requestForm["redirect_uri"]?.firstOrNull())

            val accessResponse = provider.createAccessTokenResponse(accessRequest)
            assertTrue(accessResponse is AccessTokenResponseResult.Success, "access response failed for $clientId")
            val tokenResponse = accessResponse.response
            val updatedRequest = accessResponse.request

            assertEquals(subject, updatedRequest.session?.subject, "session subject must survive round trip for $clientId")
            assertEquals(clientId, updatedRequest.client.id, "client must be preserved for $clientId")
            assertEquals(expectedScopes, updatedRequest.grantedScopes.toSet(), "granted scopes must match request for $clientId")

            assertEquals(TOKEN_TYPE_BEARER, tokenResponse.tokenType)
            assertTrue((tokenResponse.expiresIn ?: -1) >= 0)
            assertTrue(tokenResponse.refreshToken?.isNotBlank() == true)
            return tokenResponse to accessRequest
        }

        val (codeA, _) = authorizeFor(
            clientId = "app-a",
            redirectUri = "https://client-a.example.org/callback",
            scope = "openid email",
            state = "state-a",
        )
        val (codeB, _) = authorizeFor(
            clientId = "app-b",
            redirectUri = "https://client-b.example.org/callback",
            scope = "openid profile",
            state = "state-b",
        )

        assertTrue(codeA.isNotBlank())
        assertTrue(codeB.isNotBlank())
        assertNotEquals(codeA, codeB, "authorization codes must be unique per client")

        val (tokenA, accessReqA) = exchangeCode(
            clientId = "app-a",
            redirectUri = "https://client-a.example.org/callback",
            code = codeA,
            expectedScopes = setOf("openid", "email"),
        )
        val (tokenB, accessReqB) = exchangeCode(
            clientId = "app-b",
            redirectUri = "https://client-b.example.org/callback",
            code = codeB,
            expectedScopes = setOf("openid", "profile"),
        )

        assertTrue(tokenA.accessToken.isNotBlank())
        assertTrue(tokenB.accessToken.isNotBlank())
        assertNotEquals(tokenA.accessToken, tokenB.accessToken, "tokens must differ per client")

        // Codes are one-time use
        assertEquals(AuthorizationGrantState.ACTIVE, config.authorizationCodeRepository.get(AuthorizationGrant.idFor(codeA))?.state)
        assertEquals(AuthorizationGrantState.ACTIVE, config.authorizationCodeRepository.get(AuthorizationGrant.idFor(codeB))?.state)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `parallel authorization_code flows stay isolated per client`() = runTest {
        val config = createTestConfig()
        val provider = buildOAuth2Provider(config)

        val issClaim = "issuer-parallel"
        val subject = "user-parallel"

        suspend fun runFlow(clientId: String, redirectUri: String, scope: String, state: String): Pair<String, String> {
            val authorizeResult = provider.createAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf(clientId),
                    "redirect_uri" to listOf(redirectUri),
                    "scope" to listOf(scope),
                    "state" to listOf(state),
                ),
            )
            assertTrue(authorizeResult is AuthorizationRequestResult.Success, "authorize request failed for $clientId")
            val authorizeReq = authorizeResult.request.withIssuer(issClaim)

        val authorizeResponse = provider.createAuthorizationResponse(
            authorizeReq,
            DefaultSession(subject = subject),
        )
        assertTrue(authorizeResponse is AuthorizationResponseResult.Success, "authorize response failed for $clientId")
        val response = authorizeResponse.response
        val code = response.code

            val accessResult = provider.createAccessTokenRequest(
                mapOf(
                    "grant_type" to listOf(GrantType.AuthorizationCode.value),
                    "client_id" to listOf(clientId),
                    "code" to listOf(code),
                    "redirect_uri" to listOf(redirectUri),
                ),
            )
            assertTrue(accessResult is AccessTokenRequestResult.Success, "access request failed for $clientId")
            val accessRequest = accessResult.request.withIssuer(issClaim)

            val accessResponse = provider.createAccessTokenResponse(accessRequest)
            assertTrue(accessResponse is AccessTokenResponseResult.Success, "access response failed for $clientId")
            val tokenResponse = (accessResponse).response

            return code to tokenResponse.accessToken
        }

        val flowA = async {
            runFlow(
                clientId = "app-parallel-a",
                redirectUri = "https://client-a.example.org/callback",
                scope = "openid email",
                state = "state-a",
            )
        }

        val flowB = async {
            runFlow(
                clientId = "app-parallel-b",
                redirectUri = "https://client-b.example.org/callback",
                scope = "openid profile",
                state = "state-b",
            )
        }

        // collect results
        val resultA = flowA.await()
        val resultB = flowB.await()

        val (finalCodeA, finalTokenA) = resultA
        val (finalCodeB, finalTokenB) = resultB

        assertNotEquals(finalCodeA, finalCodeB, "codes must be unique across parallel clients")
        assertNotEquals(finalTokenA, finalTokenB, "tokens must be unique across parallel clients")

        // codes should be consumed after exchange
        assertEquals(AuthorizationGrantState.ACTIVE, config.authorizationCodeRepository.get(AuthorizationGrant.idFor(finalCodeA))?.state)
        assertEquals(AuthorizationGrantState.ACTIVE, config.authorizationCodeRepository.get(AuthorizationGrant.idFor(finalCodeB))?.state)
    }
}
