package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.credentials.CredentialParser
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.sdjwt.*
import id.walt.sdjwt.SDJwt
import id.walt.sdjwt.metadata.type.TypeMetadataFixture
import id.walt.sdjwt.metadata.type.TypeMetadataResolver
import id.walt.sdjwt.metadata.type.validateForIssuance
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntry
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialCapabilities
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.*
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class WalletMetadataChainTest {
    @Test
    fun issuedChainSurvivesSerializedReopenAndProductionRegistryProjectionThenParentSubmission() = runTest { withContext(Dispatchers.Default) {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val keys = InMemoryPolicyAwareWalletKeyStore()
        suspend fun key(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        val holder = key("holder").also { keys.addCrypto2Key(it) }
        val issuer = key("issuer")
        val leaf = "https://issuer.example/leaf"
        val parent = "https://types.example/sca-user"
        val payload = SDPayload.createSDPayload(buildJsonObject {
            put("iss", "https://issuer.example"); put("vct", leaf); put("vct#integrity", TypeMetadataFixture.LEAF_PIN)
            put("iat", Clock.System.now().epochSeconds); put("exp", Clock.System.now().epochSeconds + 3600)
            put("cnf", buildJsonObject {
                put("jwk", Json.parseToJsonElement(requireNotNull(holder.capabilities.publicKeyExporter)
                    .exportPublicKey().toPublicJwk(holder.spec).data.toByteArray().decodeToString()))
            })
            put("account_id", "account-1")
            put("accounts", buildJsonArray { add(buildJsonObject { put("iban", "DE123") }) })
        }, SDMap.generateSDMap(listOf("accounts.[].iban")))
        val metadata = TypeMetadataResolver({ TypeMetadataFixture.documents.getValue(it) })
            .resolve(leaf, TypeMetadataFixture.LEAF_PIN, requireParentIntegrity = true)
        metadata.validateForIssuance(listOf(payload)) { TypeMetadataFixture.documents.getValue(it) }
        val signer = Crypto2AsyncJWTCryptoProvider(mapOf("issuer" to Crypto2SdJwtKey(issuer, JwsAlgorithm.ES256)))
        val credential = SDJwt.createFromSignedJwt(signer.sign(payload.undisclosedPayload, "issuer", "dc+sd-jwt", emptyMap()), payload)
        val requested = mutableListOf<String>()
        var metadataRequests = 0
        val client = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            val body = when (request.url.encodedPath) {
                "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"https://issuer.example","credential_endpoint":"https://issuer.example/credential","credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"$leaf","cryptographic_binding_methods_supported":["jwk"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}}}"""
                "/.well-known/oauth-authorization-server" -> """{"issuer":"https://issuer.example","token_endpoint":"https://issuer.example/token","authorization_endpoint":"https://issuer.example/authorize","response_types_supported":["code"]}"""
                "/token" -> """{"access_token":"synthetic-token","token_type":"Bearer"}"""
                "/credential" -> buildJsonObject { put("credentials", buildJsonArray { add(buildJsonObject { put("credential", credential.toString()) }) }) }.toString()
                else -> {
                    metadataRequests++
                    TypeMetadataFixture.documents.getValue(request.url.toString()).decodeToString()
                }
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
        var publishedRecords = emptyList<RegistryEntry>()
        val registry = object : CredentialRegistry {
            override val capabilities = DigitalCredentialCapabilities("test", true, "test", true, emptyList())
            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult {
                publishedRecords = records.toList()
                return CredentialRegistrationResult.Applied(records.map { it.credentialId }.distinct().size)
            }
        }
        fun wallet(store: InMemoryCredentialStore) = Wallet(
            "chain-journey", keys, InMemoryDidStore(), store, issuanceHttpClient = client, credentialRegistry = registry,
        )
        try {
            val store = InMemoryCredentialStore()
            val first = wallet(store)
            val session = first.startIssuance(IssuanceRequest(
                offer = CredentialOfferInput.InlineJson("""{"credential_issuer":"https://issuer.example","credential_configuration_ids":["identity"],"grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"synthetic"}}}"""),
                keyId = "holder",
            ))
            assertIs<WalletIssuanceOutcome.Stored>((session as IssuanceSession.PreAuthorized).accept(clientId = "eudiw-abca"))
            assertEquals(3, metadataRequests, "Metadata requests: $requested")
            // A signed legacy neighbour with a malformed reference must not suppress healthy
            // platform registration or the later presentation preview after reopening the store.
            val legacyPayload = SDPayload.createSDPayload(
                JsonObject(payload.fullPayload + ("vct#integrity" to JsonPrimitive(""))), payload.sdMap,
            )
            val legacyWire = SDJwt.createFromSignedJwt(
                signer.sign(legacyPayload.undisclosedPayload, "issuer", "dc+sd-jwt", emptyMap()), legacyPayload,
            ).toString()
            store.addCredential(store.listCredentials().toList().single().copy(
                id = "legacy-invalid-reference", credential = CredentialParser.detectAndParse(legacyWire).second,
                metadata = null,
            ))
            val serialized = Json.encodeToString(store.listCredentials().toList())
            val restored = InMemoryCredentialStore().also { target ->
                Json.decodeFromString<List<StoredCredential>>(serialized).forEach { target.addCredential(it) }
            }
            val reopened = wallet(restored)
            val row = reopened.credentialSummaries().single { it.id != "legacy-invalid-reference" }
            assertEquals(metadata.display.single().name, row.display().title)
            assertTrue(row.claimLabels().any { it.pathJson == """["accounts",0,"iban"]""" })
            assertTrue(reopened.refreshDigitalCredentialRegistration().available)
            assertEquals(setOf(leaf, parent, "https://types.example/sca"), publishedRecords.map { it.type }.toSet())
            assertEquals(1, publishedRecords.map { it.registryEntryId }.distinct().size)
            assertTrue(publishedRecords.none { it.credentialId == "legacy-invalid-reference" })
            assertEquals(setOf(metadata.display.single().name), publishedRecords.map { it.display.name }.toSet())
            assertTrue(publishedRecords.flatMap { it.fields }.none { it.path == listOf("vct#integrity") },
                "The type metadata pin is protocol data, not a matchable user claim")
            val request = """{"response_type":"vp_token","response_mode":"dc_api","nonce":"chain-nonce","dcql_query":{"credentials":[{"id":"account","format":"dc+sd-jwt","meta":{"vct_values":["$parent"]}}]}}"""
            val preview = reopened.previewDigitalCredentialPresentation(DigitalCredentialRequest(
                DigitalCredentialProtocols.OPENID4VP_UNSIGNED, request, "https://verifier.example",
            ))
            val selected = preview.credentialOptions.single()
            val selections = listOf(PresentationCredentialSelection(selected.queryId, selected.credential.id))
            val review = reopened.reviewDigitalCredentialPresentation(
                preview.requestId,
                PresentationSelection(credentials = selections),
            )
            val reviewed = review.claims.credentials.single()
            assertEquals(selected.credential.id, reviewed.credentialId)
            val response = reopened.submitDigitalCredentialPresentation(review)
            val presentation = Json.parseToJsonElement(response.dataJson).jsonObject.getValue("vp_token")
                .jsonObject.getValue("account").jsonArray.single().jsonPrimitive.content
            assertEquals(SDJwt.parse(presentation).fullPayload, Json.parseToJsonElement(reviewed.claimsJson))
            val proof = CompactJws.verify(presentation.substringAfterLast('~'), holder, JwsAlgorithm.ES256)
            assertEquals("chain-nonce", Json.parseToJsonElement(proof.payload.decodeToString()).jsonObject.getValue("nonce").jsonPrimitive.content)
            assertEquals(3, metadataRequests, "Reopen, registry, selection and submission must reuse the fully pinned snapshot")
        } finally { client.close(); runtime.close() }
    } }
}
