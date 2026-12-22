package id.walt.issuer2.openid4vci

import id.walt.commons.config.ConfigManager
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.CryptographySoftwareKeyProvider
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.issuer2.testsupport.Issuer2CredentialScenarios
import id.walt.issuer2.testsupport.Issuer2TxCodeMode
import id.walt.issuer2.testsupport.apiClient
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.issuer2.testsupport.createWalletFlowCredentialOffer
import id.walt.issuer2.testsupport.getProfile
import id.walt.issuer2.testsupport.installIssuer2WithConfigFiles
import id.walt.issuer2.testsupport.issuer2ConfigDir
import id.walt.issuer2.testsupport.issuer2TestJson
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.sdjwt.SDField
import id.walt.sdjwt.SDJwt
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier2.OSSVerifier2ServiceConfig
import id.walt.verifier2.Verifier2Service
import id.walt.verifier2.data.DcApiAnnexDFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.PresentationCredentialSelection
import id.walt.wallet2.handlers.PreviewDcApiPresentationRequest
import id.walt.wallet2.handlers.ReceiveCredentialRequest
import id.walt.wallet2.handlers.SubmitDcApiPresentationRequest
import id.walt.wallet2.handlers.WalletIssuanceHandler
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.DcApiWallet
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EudiPidSdJwtDisclosureIntegrationTest {
    private val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidSdJwt" }

    @AfterEach
    fun clearConfig() = clearIssuer2TestEnvironment()

    @Test
    fun serviceProfileSupportsIndividualDisclosures() = checkProfile(issuer2ConfigDir().resolve("issuer2-profiles.conf"))

    @Test
    fun composeProfileSupportsIndividualDisclosures() = checkProfile(
        issuer2ConfigDir().parent.parent.parent.resolve("docker-compose/issuer-api2/config/issuer2-profiles.conf"),
    )

    private fun checkProfile(profilesFile: Path) = testApplication {
        installIssuer2WithConfigFiles(
            profilesFile = profilesFile,
            configureServiceConfig = { it.copy(baseUrl = "https://localhost") },
        )
        val verifierBase = "https://verifier.example/verification-session"
        val origin = "https://verifier.example"
        ConfigManager.registerConfig("verifier-service", OSSVerifier2ServiceConfig::class)
        ConfigManager.loadedConfigurations["verifier-service" to OSSVerifier2ServiceConfig::class] =
            OSSVerifier2ServiceConfig(urlPrefix = verifierBase, urlHost = "openid4vp://authorize")
        externalServices {
            hosts(origin) {
                install(ContentNegotiation) { json(Json(issuer2TestJson) { encodeDefaults = true }) }
                install(SSE)
                routing { Verifier2Service.run { registerRoute() } }
            }
        }

        val http = apiClient()
        val profile = http.getProfile(scenario.profileId)
        assertEquals(scenario.credentialConfigurationId, profile.credentialConfigurationId)
        val runtime = CryptoRuntime(listOf(CryptographySoftwareKeyProvider()))
        try {
            val holderKey = runtime.generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("pid-holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
            )
            val wallet = Wallet(
                id = "pid-wallet",
                keyStores = listOf(InMemoryKeyStore().also { it.addCrypto2Key(holderKey) }),
                credentialStores = listOf(InMemoryCredentialStore()),
            )
            val offer = http.createWalletFlowCredentialOffer(
                scenario = scenario,
                authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
                txCodeMode = Issuer2TxCodeMode.NONE,
            )
            val stored = WalletIssuanceHandler.receiveCredentialFlow(
                wallet, ReceiveCredentialRequest(offerUrl = Url(offer.credentialOffer)), httpClient = http,
            ).toList().single()
            val credential = assertIs<SdJwtCredential>(stored.credential)
            val issued = SDJwt.parse(assertNotNull(credential.signedWithDisclosures))
            assertTrue(issued.sdPayload.verifyDisclosures())
            assertEquals(scenario.credentialConfigurationId, issued.undisclosedPayload.getValue("vct").jsonPrimitive.content)
            assertTrue("jwk" in issued.undisclosedPayload.getValue("cnf").jsonObject)
            assertTrue(issued.undisclosedPayload.keys.containsAll(setOf("iss", "nbf", "exp", "_sd_alg")))

            for ((name, value) in profile.credentialData) {
                assertEquals(value, credential.credentialData[name], "Wallet must retain the full value of $name")
            }

            // Cover every emitted claim, including claims added by issuance mappings.
            // Adding a private claim to either profile without a disclosure rule must fail this regression.
            val publicClaims = setOf("iss", "nbf", "exp", "cnf", "vct", "vct#integrity", "aka_vcts", "status", "_sd_alg", "display")
            val privateClaims = issued.fullPayload.filterKeys { it !in publicClaims }
            val issuedMap = issued.sdMap
            for ((name, value) in privateClaims) {
                assertIndividuallyDisclosable(value, issuedMap[name], name)
            }
            assertTrue("iat" in privateClaims, "The issuance timestamp must still be mapped")

            val data = profile.credentialData
            val names = listOf("given_name", "family_name")
            val namesAndBirthdate = names + "birthdate"
            val cases = listOf(
                names.map { ClaimsQuery(pathStrings = listOf(it)) } to
                    JsonObject(data.filterKeys { it in names }),
                namesAndBirthdate.map { ClaimsQuery(pathStrings = listOf(it)) } to
                    JsonObject(data.filterKeys { it in namesAndBirthdate }),
                listOf(ClaimsQuery(pathStrings = listOf("address", "country"))) to buildJsonObject {
                    put("address", JsonObject(data.getValue("address").jsonObject.filterKeys { it == "country" }))
                },
                listOf(ClaimsQuery(pathStrings = listOf("place_of_birth", "country"))) to buildJsonObject {
                    put("place_of_birth", JsonObject(data.getValue("place_of_birth").jsonObject.filterKeys { it == "country" }))
                },
                listOf(ClaimsQuery(path = listOf(JsonPrimitive("nationalities"), JsonNull))) to buildJsonObject {
                    put("nationalities", data.getValue("nationalities"))
                },
                listOf(
                    ClaimsQuery(
                        path = listOf(JsonPrimitive("nationalities"), JsonNull),
                        values = listOf(JsonPrimitive("CH")),
                    ),
                ) to buildJsonObject {
                    put("nationalities", JsonArray(listOf(JsonPrimitive("CH"))))
                },
            )
            val transactionDataTypes = TransactionDataTypeRegistry(emptySet())
            for ((claims, expected) in cases) {
                val setup = DcApiAnnexDFlowSetup(
                    core = GeneralFlowConfig(
                        dcqlQuery = DcqlQuery(credentials = listOf(
                            CredentialQuery(
                                id = "pid",
                                format = CredentialFormat.DC_SD_JWT,
                                meta = SdJwtVcMeta(vctValues = listOf(scenario.credentialConfigurationId)),
                                claims = claims,
                            ),
                        )),
                    ),
                    expectedOrigins = listOf(origin),
                )
                val created = http.post("$verifierBase/create") {
                    contentType(ContentType.Application.Json)
                    setBody<VerificationSessionSetup>(setup)
                }.also { assertTrue(it.status.isSuccess(), it.bodyAsText()) }.body<VerificationSessionCreationResponse>()
                val envelope = http.get("$verifierBase/${created.sessionId}/request").body<JsonObject>()
                val request = envelope.getValue("digital").jsonObject.getValue("requests").jsonArray.single().jsonObject
                val preview = WalletPresentationHandler.previewDcApiPresentation(
                    wallet,
                    PreviewDcApiPresentationRequest(
                        request.getValue("protocol").jsonPrimitive.content,
                        request.getValue("data").jsonObject,
                        origin,
                    ),
                    transactionDataTypeRegistry = transactionDataTypes,
                )
                val submission = SubmitDcApiPresentationRequest(
                    preview.requestId, listOf(PresentationCredentialSelection("pid", stored.id)),
                )
                val reviewed = WalletPresentationHandler.reviewDcApiPresentation(wallet, submission).credentials.single().claims
                assertEquals(expected, JsonObject(reviewed.filterKeys { it in privateClaims }), claims.toString())

                val response = WalletPresentationHandler.submitDcApiPresentation(
                    wallet, submission, transactionDataTypeRegistry = transactionDataTypes,
                )
                val accepted = http.post("$verifierBase/${created.sessionId}/response") {
                    contentType(ContentType.Application.Json)
                    setBody(DcApiWallet.encodeResponse(response))
                }
                val result = http.get("$verifierBase/${created.sessionId}/info").body<Verification2Session>()
                assertTrue(accepted.status.isSuccess(), "$claims: ${accepted.bodyAsText()} (${result.failure?.reason})")
                assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, result.status, claims.toString())
                val received = assertNotNull(result.presentedCredentials).getValue("pid").single().credentialData
                assertEquals(expected, JsonObject(received.filterKeys { it in privateClaims }), claims.toString())
                assertEquals(reviewed, received)
            }
        } finally {
            runtime.close()
        }
    }

    private fun assertIndividuallyDisclosable(value: JsonElement, field: SDField?, path: String) {
        val disclosure = assertNotNull(field, "No issued claim at $path")
        assertTrue(disclosure.sd, "$path must have its own disclosure")
        when (value) {
            is JsonObject -> value.forEach { (key, child) ->
                assertIndividuallyDisclosable(child, disclosure.children?.get(key), "$path.$key")
            }
            is JsonArray -> value.forEachIndexed { index, child ->
                assertIndividuallyDisclosable(child, disclosure.arrayChildren?.elements?.getOrNull(index), "$path[$index]")
            }
            else -> Unit
        }
    }
}
