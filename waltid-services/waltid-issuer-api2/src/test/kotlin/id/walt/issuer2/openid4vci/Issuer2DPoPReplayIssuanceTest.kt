package id.walt.issuer2.openid4vci

import id.walt.commons.testing.LocalOAuthIdentityProvider
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.issuer2.testsupport.*
import id.walt.openid4vci.offers.AuthenticationMethod
import id.waltid.openid4vci.wallet.dpop.DPoPProofBuilder
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.java.Java
import io.ktor.client.request.*
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Issuer2DPoPReplayIssuanceTest {
    @AfterEach
    fun clear() = clearIssuer2TestEnvironment()

    @Test
    fun walletInitiatedSdJwt() = issue(Issuer2CredentialScenarios.identitySdJwt, withOffer = false)

    @Test
    fun issuerInitiatedSdJwt() = issue(Issuer2CredentialScenarios.identitySdJwt, withOffer = true)

    @Test
    fun walletInitiatedMdoc() = issue(Issuer2CredentialScenarios.isoMdl, withOffer = false)

    @Test
    fun issuerInitiatedMdoc() = issue(Issuer2CredentialScenarios.isoMdl, withOffer = true)

    private fun issue(scenario: Issuer2CredentialScenario, withOffer: Boolean) = testApplication {
        LocalOAuthIdentityProvider().use { idp ->
            installIssuer2WithConfigFiles(
                configureAuthenticationConfig = {
                    it.copy(
                        authorizeUrl = "${idp.baseUrl}/authorize",
                        accessTokenUrl = "${idp.baseUrl}/token",
                        clientSecret = "local-test",
                    )
                },
                configureServiceConfig = { it.copy(requireDpop = true, clientAuthenticationConfig = null) },
            )
            val client = apiClient()
            val wallet = Issuer2WalletFlowDriver(client)
            val issuer = "$KTOR_TEST_APPLICATION_BASE_URL/openid4vci"
            val metadata = IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(issuer).metadata
            val issuerState = if (withOffer) {
                val offer = client.createWalletFlowCredentialOffer(scenario, AuthenticationMethod.AUTHORIZED)
                assertNotNull(wallet.resolve(offer).offer.grants?.authorizationCode?.issuerState)
            } else null
            val redirectUri = "https://wallet.example/callback"
            val clientId = "issuer2-wallet-test"
            val authorize = client.get("$issuer/authorize") {
                parameter("response_type", "code")
                parameter("client_id", clientId)
                parameter("redirect_uri", redirectUri)
                parameter("scope", scenario.credentialConfigurationId)
                parameter("state", "wallet-state")
                issuerState?.let { parameter("issuer_state", it) }
            }
            val login = client.get(location(authorize))
            val callback = HttpClient(Java) { followRedirects = false }.use { location(it.get(location(login))) }
            val code = assertNotNull(Url(location(client.get(callback))).parameters["code"])
            val keyRequest = GenerateSoftwareKeyRequest(KeyId("dpop"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
            val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(keyRequest)
            val proofs = DPoPProofBuilder()
            val tokenUri = "$issuer/token"
            suspend fun exchange(): HttpResponse {
                val proof = proofs.buildProof(key, "POST", tokenUri)
                return client.submitForm(tokenUri, parameters {
                    append("grant_type", "authorization_code")
                    append("code", code)
                    append("client_id", clientId)
                    append("redirect_uri", redirectUri)
                }) { header("DPoP", proof) }
            }
            val tokenResponse = exchange()
            assertEquals(HttpStatusCode.OK, tokenResponse.status, tokenResponse.bodyAsText())
            val tokens = tokenResponse.body<JsonObject>()
            assertEquals("DPoP", tokens.getValue("token_type").jsonPrimitive.content)
            val token = tokens.getValue("access_token").jsonPrimitive.content
            val holderProof = wallet.buildJwtProofs(metadata, scenario.credentialConfigurationId, clientId = clientId)
            val body = credentialRequest(scenario.credentialConfigurationId, holderProof)
            val proof = proofs.buildProof(key, "POST", metadata.credentialEndpoint, accessToken = token)
            suspend fun credential(dpop: String = proof, credentialBody: JsonObject = body) = client.post(metadata.credentialEndpoint) {
                header(HttpHeaders.Authorization, "DPoP $token")
                header("DPoP", dpop)
                contentType(ContentType.Application.Json)
                setBody(credentialBody)
            }
            val issued = credential()
            assertEquals(HttpStatusCode.OK, issued.status, issued.bodyAsText())
            val names = mapOf("given_name" to "Jane", "family_name" to "Doe")
            if (scenario == Issuer2CredentialScenarios.isoMdl) {
                assertIsoMdlCredentialPayload(issued.body(), names)
            } else {
                assertSdJwtVcCredentialPayload(issued.body(), "/${scenario.credentialConfigurationId}", setOf("birthdate"), names)
            }
            val duplicate = credential()
            assertEquals(HttpStatusCode.Unauthorized, duplicate.status)
            assertEquals("invalid_dpop_proof", duplicate.body<JsonObject>().getValue("error").jsonPrimitive.content)
            assertTrue(duplicate.headers[HttpHeaders.WWWAuthenticate].orEmpty().startsWith("DPoP error=\"invalid_dpop_proof\""))
            val freshBody = credentialRequest(scenario.credentialConfigurationId,
                wallet.buildJwtProofs(metadata, scenario.credentialConfigurationId, clientId = clientId))
            val acceptedAgain = credential(proofs.buildProof(key, "POST", metadata.credentialEndpoint, accessToken = token), freshBody)
            assertEquals(HttpStatusCode.OK, acceptedAgain.status, acceptedAgain.bodyAsText())
            val repeat = exchange()
            assertEquals(HttpStatusCode.BadRequest, repeat.status)
            assertEquals("invalid_grant", repeat.body<JsonObject>().getValue("error").jsonPrimitive.content)
            val revoked = credential(
                proofs.buildProof(key, "POST", metadata.credentialEndpoint, accessToken = token),
                credentialRequest(scenario.credentialConfigurationId,
                    wallet.buildJwtProofs(metadata, scenario.credentialConfigurationId, clientId = clientId)),
            )
            assertEquals(HttpStatusCode.Unauthorized, revoked.status, revoked.bodyAsText())
            assertEquals("invalid_token", revoked.body<JsonObject>().getValue("error").jsonPrimitive.content)

        }
    }

    private suspend fun location(response: HttpResponse): String {
        assertEquals(HttpStatusCode.Found, response.status, response.bodyAsText())
        return assertNotNull(response.headers[HttpHeaders.Location])
    }
}
