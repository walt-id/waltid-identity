package id.walt.issuer2.openid4vci

import id.walt.openid4vci.proofs.attestation.KeyAttestationConfig
import id.walt.openid4vci.proofs.attestation.KeyAttestationVerificationMethod
import id.walt.sdjwt.SDJwtVC
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.JweUtils
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.DidService
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.models.CredentialOfferRuntimeOverrides
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.testsupport.Issuer2CredentialScenario
import id.walt.issuer2.testsupport.Issuer2CredentialFamily
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.service.openid4vci.CredentialProofKeyAcceptance
import id.walt.issuer2.service.openid4vci.IssuedCredentialCommitment
import id.walt.ktornotifications.SseNotifier
import id.walt.issuer2.testsupport.Issuer2CredentialScenarios
import id.walt.issuer2.testsupport.Issuer2TxCodeMode
import id.walt.issuer2.testsupport.Issuer2WalletFlowDriver
import id.walt.issuer2.testsupport.ResolvedCredentialOffer
import id.walt.issuer2.testsupport.apiClient
import id.walt.issuer2.testsupport.assertGenericServerErrorDescription
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.issuer2.testsupport.createWalletFlowCredentialOffer
import id.walt.issuer2.testsupport.credentialRequest
import id.walt.issuer2.testsupport.getSession
import id.walt.issuer2.testsupport.installIssuer2WithConfigFiles
import id.walt.did.dids.registrar.dids.DidJwkCreateOptions
import id.walt.did.dids.registrar.local.jwk.DidJwkRegistrar
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.clientauth.ClientAuthenticationConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationMethodConfig
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.proofs.Proofs
import id.walt.openid4vci.proofs.ProofType
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import id.walt.sdjwt.metadata.type.SdJwtVcTypeMetadataDraft04
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.io.encoding.Base64

class Issuer2CredentialProofValidationTest {

    private val employeeMapping = buildJsonObject {
        put("sub", "<subjectDid>")
        put("holder", buildJsonObject { put("id", "<subjectDid>") })
    }

    @AfterEach
    fun clearConfig() {
        clearIssuer2TestEnvironment()
    }

    @Test
    fun `encrypted credential response prohibits caching through the HTTP route`() = testApplication {
        val issuerKey = JWKKey.generate(KeyType.secp256r1)
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val serializedIssuerKey = KeySerialization.serializeKey(issuerKey)
        installIssuer2WithConfigFiles(configureServiceConfig = {
            it.copy(credentialEncryptionKey = serializedIssuerKey)
        })
        val flow = prepareFlow(apiClient())
        val proofs = proof(walletKey, flow.nonce())
        val encryptionJwk = JsonObject(walletKey.getPublicKey().exportJWKObject() + mapOf(
            "alg" to JsonPrimitive(CredentialEncryptionProfile.ALG_ECDH_ES),
            "use" to JsonPrimitive(CredentialEncryptionProfile.KEY_USE_ENC),
        ))
        val payload = JsonObject(credentialRequest(
            flow.resolvedOffer.offer.credentialConfigurationIds.single(), proofs,
        ) + ("credential_response_encryption" to buildJsonObject {
            put("jwk", encryptionJwk)
            put("enc", CredentialEncryptionProfile.ENC_A128GCM)
        }))
        val requestJwe = JweUtils.toJWE(
            payload = payload,
            jwk = issuerKey.getPublicKey().exportJWK(),
            alg = CredentialEncryptionProfile.ALG_ECDH_ES,
            enc = CredentialEncryptionProfile.ENC_A128GCM,
            headerParams = mapOf("kid" to JsonPrimitive(issuerKey.getKeyId())),
        )
        val response = flow.client.post(flow.resolvedOffer.issuerMetadata.credentialEndpoint) {
            bearerAuth(flow.accessToken)
            contentType(ContentType.parse(CredentialEncryptionProfile.MEDIA_TYPE_JWT))
            setBody(requestJwe)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals(CredentialEncryptionProfile.MEDIA_TYPE_JWT, response.contentType()?.withoutParameters()?.toString())
        val decrypted = JweUtils.parseJWE(response.bodyAsText(), walletKey.exportJWK()).payload
        assertTrue((decrypted["credentials"] as JsonArray).isNotEmpty())
    }

    @Test
    fun `validates proof before key acceptance and signing`() = testApplication {
        val acceptanceCalls = AtomicInteger()
        installIssuer2WithConfigFiles(
            credentialProofKeyAcceptance = CredentialProofKeyAcceptance { _, _ ->
                acceptanceCalls.incrementAndGet()
                true
            }
        )
        val flow = prepareFlow(apiClient())
        val key = JWKKey.generate(KeyType.secp256r1)
        val now = Clock.System.now().epochSeconds

        suspend fun assertRejected(
            proofs: Proofs,
            expectedError: String = CredentialErrorCodes.INVALID_PROOF,
        ) {
            assertRejectedCredentialRequest(flow.request(proofs), expectedError)
            assertEquals(0, acceptanceCalls.get())
            val session = flow.client.getSession(flow.sessionId)
            assertEquals(IssuanceSessionStatus.ACTIVE, session.status)
            assertFalse(session.isClosed)
        }

        assertRejected(proof(key, nonce = flow.nonce(), audience = JsonPrimitive("https://wrong.example")))
        for (audience in listOf(
            JsonArray(listOf(JsonPrimitive(flow.resolvedOffer.issuerMetadata.credentialIssuer))),
            JsonArray(listOf(JsonPrimitive("https://other.example"), JsonPrimitive(flow.resolvedOffer.issuerMetadata.credentialIssuer))),
        )) {
            assertRejected(proof(key, nonce = flow.nonce(), audience = audience))
        }
        assertRejected(proof(key, nonce = flow.nonce(), issuedAt = now - 10.minutes.inWholeSeconds))
        assertRejected(proof(key, nonce = flow.nonce(), issuedAt = now + 2.minutes.inWholeSeconds))
        assertRejected(proof(key, nonce = null), CredentialErrorCodes.INVALID_NONCE)
        assertRejected(proof(key, nonce = UUID.randomUUID().toString()), CredentialErrorCodes.INVALID_NONCE)
        assertRejected(proof(key, nonce = flow.nonce(), type = "JWT"))
        assertRejected(Proofs(), CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST)
        assertRejected(Proofs(jwt = listOf("not-a-jwt")))
        assertRejected(proof(key, nonce = flow.nonce(), kid = "did:example:unrelated#key-1"))
        val holderDid = DidJwkRegistrar().registerByKey(key, DidJwkCreateOptions(KeyType.secp256r1)).did
        assertRejected(
            withConflictingMalformedJwk(proof(
                key = key,
                nonce = flow.nonce(),
                kid = "$holderDid#0",
                includeJwk = false,
            ), key)
        )
        val reusableNonce = flow.nonce()
        assertRejected(
            proof(
                key = key,
                signingKey = JWKKey.generate(KeyType.secp256r1),
                nonce = reusableNonce,
            )
        )

        val validProof = proof(
            key = key,
            nonce = reusableNonce,
            audience = JsonPrimitive(flow.resolvedOffer.issuerMetadata.credentialIssuer),
        ).jwt.orEmpty().single()
        val response = flow.request(Proofs(jwt = listOf(validProof)))
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals(1, acceptanceCalls.get())
    }

    /**
     * Nonces stay valid until they expire, so a rejected proof key can be retried with the same
     * proof. Every attempt must reach key acceptance again and must leave the session issuable.
     */
    @Test
    fun `retrying a rejected proof key keeps the session issuable`() = testApplication {
        val acceptanceCalls = AtomicInteger()
        installIssuer2WithConfigFiles(
            credentialProofKeyAcceptance = CredentialProofKeyAcceptance { _, _ ->
                acceptanceCalls.incrementAndGet()
                false
            }
        )
        val flow = prepareFlow(apiClient())
        val proofs = proof(
            key = JWKKey.generate(KeyType.secp256r1),
            nonce = flow.nonce(),
            audience = JsonPrimitive(flow.resolvedOffer.issuerMetadata.credentialIssuer),
        )

        assertRejectedCredentialRequest(flow.request(proofs))
        assertEquals(1, acceptanceCalls.get())

        assertRejectedCredentialRequest(flow.request(proofs))
        assertEquals(2, acceptanceCalls.get())
        val session = flow.client.getSession(flow.sessionId)
        assertEquals(IssuanceSessionStatus.ACTIVE, session.status)
        assertFalse(session.isClosed)
    }

    @Test
    fun `employee subject claims use the proven key for bare JWK and preserve a wallet DID`() = testApplication {
        val scenario = Issuer2CredentialScenarios.identitySdJwt
        installIssuer2WithConfigFiles(
            configureProfilesConfig = { config ->
                val profile = config.profiles.getValue(scenario.profileId)
                val employee = profile.copy(mapping = JsonObject(profile.mapping.orEmpty() + employeeMapping))
                config.copy(profiles = config.profiles + (scenario.profileId to employee))
            },
            configureMetadataConfig = { config ->
                val type = Json.decodeFromString<SdJwtVcTypeMetadataDraft04>(
                    """{"claims":[{"path":["sub"],"mandatory":true},{"path":["holder","id"],"mandatory":true}]}"""
                )
                config.copy(sdJwtVcTypeMetadataConfiguration = config.sdJwtVcTypeMetadataConfiguration +
                    (scenario.credentialConfigurationId to type))
            },
        )
        val client = apiClient()
        val holder = JWKKey.generate(KeyType.secp256r1)
        val didKey = DidService.registerByKey("key", holder).did
        val didJwk = DidService.registerByKey("jwk", holder).did
        for (kid in listOf(null, "$didKey#${didKey.substringAfterLast(':')}", "$didJwk#0")) {
            val flow = prepareFlow(client, scenario)
            val proofs = proof(holder, flow.nonce(), kid = kid, includeJwk = kid == null)
            val response = flow.request(proofs)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val jwt = response.body<JsonObject>().getValue("credentials").jsonArray.single().jsonObject
                .getValue("credential").jsonPrimitive.content
            val subject = assertMappedHolder(SDJwtVC.parse(jwt), holder)
            if (kid == null) assertTrue(subject.startsWith("did:jwk:")) else assertEquals(kid.substringBefore('#'), subject)
        }
    }

    private suspend fun assertMappedHolder(credential: SDJwtVC, holder: Key): String {
        val payload = credential.fullPayload
        val subject = payload.getValue("sub").jsonPrimitive.content
        assertEquals(subject, payload.getValue("holder").jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse('#' in subject)
        val thumbprint = holder.getThumbprint()
        val resolved = Crypto2DidService.resolveToKeys(subject).getOrThrow().single()
        assertEquals(thumbprint, Jwk.sha256Thumbprint(resolved.exportPublicJwk()))
        val cnf = requireNotNull(credential.holderKeyJWK)
        assertEquals(thumbprint, JWKKey.importJWK(cnf.toString()).getOrThrow().getThumbprint())
        return subject
    }

    @Test
    fun `batch checks the public keys bound to the signed copies`() = testApplication {
        val commitments = mutableListOf<Pair<List<JsonObject>, List<JsonElement>>>()
        installIssuer2WithConfigFiles(credentialProofKeyCommitment = IssuedCredentialCommitment { _, keys, credentials ->
            commitments += keys to credentials.map { it.credential }
            true
        })
        val flow = prepareFlow(apiClient())
        val first = JWKKey.generate(KeyType.secp256r1)
        val second = JWKKey.generate(KeyType.secp256r1)
        suspend fun signedProof(key: Key, kid: String): String {
            val jwk = JsonObject(key.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive(kid)))
            return proof(key, flow.nonce(), jwk = jwk).jwt!!.single()
        }
        val firstProof = signedProof(first, "one")
        val sameKey = signedProof(first, "two")
        assertRejectedCredentialRequest(flow.request(Proofs(jwt = listOf(firstProof, sameKey))))

        val issued = flow.request(Proofs(jwt = listOf(firstProof, signedProof(second, "one"))))
        assertEquals(HttpStatusCode.OK, issued.status, issued.bodyAsText())
        val (keys, credentials) = commitments.single()
        val committedKeys = keys.map { JWKKey.importJWK(it.toString()).getOrThrow().getThumbprint() }
        assertEquals(listOf(first.getThumbprint(), second.getThumbprint()), committedKeys)
        assertEquals(committedKeys, issued.sdJwtHolderThumbprints())
        val walletBatch = issued.body<JsonObject>().getValue("credentials").jsonArray
        assertEquals(credentials, walletBatch.map { it.jsonObject.getValue("credential") })

        val single = flow.request(Proofs(jwt = listOf(sameKey)))
        assertEquals(HttpStatusCode.OK, single.status, single.bodyAsText())
    }

    @Test
    fun failedCommitmentHidesBackendDetailsAndAllowsRetry() = testApplication {
        val attempts = AtomicInteger()
        installIssuer2WithConfigFiles(credentialProofKeyCommitment = IssuedCredentialCommitment { _, _, _ ->
            if (attempts.incrementAndGet() == 1) error("private expiry store failure")
            true
        })
        val flow = prepareFlow(apiClient())
        val key = JWKKey.generate(KeyType.secp256r1)
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)
        val response = flow.request(proof(key, flow.nonce()))
        assertEquals(1, attempts.get())
        assertEquals(HttpStatusCode.InternalServerError, response.status, response.bodyAsText())
        val publicError = response.body<JsonObject>()
        assertEquals(setOf("error", "error_description"), publicError.keys)
        assertEquals("server_error", publicError.getValue("error").jsonPrimitive.content)
        val description = publicError.getValue("error_description").jsonPrimitive.content
        assertGenericServerErrorDescription("Credential request processing failed", description)
        val event = events.replayCache.single { it.target == flow.sessionId && it.error == "server_error" }
        assertEquals(description, event.errorDescription)

        assertEquals(HttpStatusCode.OK, flow.request(proof(key, flow.nonce())).status)
        assertEquals(2, attempts.get())
    }

    @Test
    fun refusedCommitmentReturnsNoCredentials() = testApplication {
        var refused = false
        installIssuer2WithConfigFiles(credentialProofKeyCommitment = IssuedCredentialCommitment { _, _, credentials ->
            refused = credentials.isNotEmpty()
            false
        })
        val flow = prepareFlow(apiClient())
        val response = flow.request(proof(JWKKey.generate(KeyType.secp256r1), flow.nonce()))
        assertTrue(refused)
        assertRejectedCredentialRequest(response)
        assertFalse("credentials" in response.body<JsonObject>())
    }

    @Test
    fun `an offer pinned to one key can issue a single copy`() = testApplication {
        installIssuer2WithConfigFiles()
        val holder = JWKKey.generate(KeyType.secp256r1)
        val flow = prepareFlow(apiClient(), runtimeOverrides = CredentialOfferRuntimeOverrides(
            expectedCredentialProofKeyJwk = holder.getPublicKey().exportJWKObject(),
        ))
        val pinned = proof(holder, flow.nonce())
        val other = proof(JWKKey.generate(KeyType.secp256r1), flow.nonce())
        assertRejectedCredentialRequest(flow.request(Proofs(jwt = pinned.jwt!! + other.jwt!!)))
        assertRejectedCredentialRequest(flow.request(Proofs(jwt = pinned.jwt!! + pinned.jwt!!)))
        val single = flow.request(pinned)
        assertEquals(HttpStatusCode.OK, single.status, single.bodyAsText())
        assertEquals(listOf(holder.getThumbprint()), single.sdJwtHolderThumbprints())
    }

    @Test
    fun `non-DID proof kid resolves attested bindings before acceptance and issuance`() = testApplication {
        val attester = JWKKey.generate(KeyType.secp256r1)
        val holders = List(3) { JWKKey.generate(KeyType.secp256r1) }
        var acceptedKeys: List<JsonObject>? = null
        var acceptBindings = false
        val attesterJwk = attester.getPublicKey().exportJWKObject()
        installIssuer2WithConfigFiles(
            credentialProofKeyAcceptance = CredentialProofKeyAcceptance { _, keys -> acceptedKeys = keys; acceptBindings },
            configureServiceConfig = { it.copy(keyAttestationConfig = KeyAttestationConfig(
                KeyAttestationVerificationMethod.StaticJwk(attesterJwk),
            )) },
        )
        val flow = prepareFlow(apiClient(), runtimeOverrides = CredentialOfferRuntimeOverrides(mapping = employeeMapping))
        val nonce = flow.nonce()
        val now = Clock.System.now().epochSeconds
        val inner = attester.signJws(buildJsonObject {
            put("iat", now)
            put("exp", now + 300)
            put("nonce", nonce)
            put("attested_keys", JsonArray(holders.mapIndexed { index, holder ->
                JsonObject(holder.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive(if (index == 1) "0" else "key-$index")))
            }))
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("key-attestation+jwt")))
        val outer = holders[1].signJws(buildJsonObject {
            put("aud", flow.resolvedOffer.issuerMetadata.credentialIssuer)
            put("iat", now)
            put("nonce", nonce)
        }.toString().encodeToByteArray(), mapOf(
            "typ" to JsonPrimitive("openid4vci-proof+jwt"),
            "kid" to JsonPrimitive("0"),
            "key_attestation" to JsonPrimitive(inner),
        ))
        val expected = holders.map { it.getThumbprint() }
        assertRejectedCredentialRequest(flow.request(Proofs(jwt = listOf(outer))))
        assertEquals(expected, requireNotNull(acceptedKeys).map { JWKKey.importJWK(it.toString()).getOrThrow().getThumbprint() })
        assertEquals(IssuanceSessionStatus.ACTIVE, flow.client.getSession(flow.sessionId).status)
        acceptBindings = true
        val response = flow.request(Proofs(jwt = listOf(outer)))
        assertEquals(HttpStatusCode.OK, response.status)
        val credentials = response.body<JsonObject>().getValue("credentials").jsonArray
        assertEquals(holders.size, credentials.size)
        for ((entry, holder) in credentials.zip(holders)) {
            val jwt = entry.jsonObject.getValue("credential").jsonPrimitive.content
            assertTrue(assertMappedHolder(SDJwtVC.parse(jwt), holder).startsWith("did:jwk:"))
        }
    }

    @Test
    fun `standalone W3C attestation verifies holder DIDs and permits retry after a mismatched key`() = testApplication {
        val attester = JWKKey.generate(KeyType.secp256r1)
        val attesterJwk = attester.getPublicKey().exportJWKObject()
        val openBadge = Issuer2CredentialScenarios.openBadgeCredential
        installIssuer2WithConfigFiles(
            configureMetadataConfig = { metadata ->
                val configuration = metadata.credentialConfigurations.getValue(openBadge.credentialConfigurationId).jsonObject
                val proofs = configuration.getValue("proof_types_supported").jsonObject
                metadata.copy(credentialConfigurations = metadata.credentialConfigurations + (
                    openBadge.credentialConfigurationId to JsonObject(configuration + (
                        "proof_types_supported" to JsonObject(proofs + (
                            ProofType.ATTESTATION.value to buildJsonObject {
                                put("proof_signing_alg_values_supported", JsonArray(listOf(JsonPrimitive("ES256"))))
                            }
                        ))
                    ))
                ))
            },
            configureServiceConfig = { it.copy(
                keyAttestationConfig = KeyAttestationConfig(KeyAttestationVerificationMethod.StaticJwk(attesterJwk)),
                clientAuthenticationConfig = ClientAuthenticationConfig(listOf(ClientAuthenticationMethodConfig.PreAuthAnonymous)),
            ) },
        )
        val flow = prepareFlow(apiClient(), openBadge)
        val holders = List(2) { JWKKey.generate(KeyType.secp256r1) }
        assertRejectedCredentialRequest(flow.request(proof(holders.first(), flow.nonce())))
        val dids = holders.map { DidJwkRegistrar().registerByKey(it, DidJwkCreateOptions(KeyType.secp256r1)).did }
        val nonce = flow.nonce()
        for (valid in listOf(false, true)) {
            val jwt = attester.signJws(buildJsonObject {
                put("iat", Clock.System.now().epochSeconds)
                put("nonce", nonce)
                put("attested_keys", JsonArray(holders.mapIndexed { index, holder ->
                    val did = if (!valid && index == 1) dids[0] else dids[index]
                    JsonObject(holder.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive("$did#0")))
                }))
            }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("key-attestation+jwt")))
            val example = Issuer2RequestExamples.W3C_CREDENTIAL_REQUEST_WITH_ATTESTATION_PROOF
            val response = flow.client.post(flow.resolvedOffer.issuerMetadata.credentialEndpoint) {
                bearerAuth(flow.accessToken)
                contentType(ContentType.Application.Json)
                setBody(JsonObject(example + ("proofs" to buildJsonObject {
                    put(ProofType.ATTESTATION.value, JsonArray(listOf(JsonPrimitive(jwt))))
                })))
            }
            if (!valid) {
                assertRejectedCredentialRequest(response)
                assertEquals(IssuanceSessionStatus.ACTIVE, flow.client.getSession(flow.sessionId).status)
            } else {
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val credentials = response.body<JsonObject>().getValue("credentials").jsonArray
                assertEquals(dids, credentials.map {
                    val encoded = it.jsonObject.getValue("credential").jsonPrimitive.content.split('.')[1]
                    kotlinx.serialization.json.Json.parseToJsonElement(Base64.UrlSafe.decode(encoded).decodeToString())
                        .jsonObject.getValue("sub").jsonPrimitive.content
                })
            }
        }
    }

    @Test
    fun `shipped catalog does not require JWT key attestation`() = testApplication {
        val attester = JWKKey.generate(KeyType.secp256r1)
        val holder = JWKKey.generate(KeyType.secp256r1)
        val trusted = attester.getPublicKey().exportJWKObject()
        installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(
            keyAttestationConfig = KeyAttestationConfig(KeyAttestationVerificationMethod.StaticJwk(trusted)),
            clientAuthenticationConfig = ClientAuthenticationConfig(listOf(ClientAuthenticationMethodConfig.PreAuthAnonymous)),
        ) })
        val client = apiClient()
        for (general in Issuer2CredentialScenarios.configured.filter {
            it.credentialConfigurationId !in Issuer2CredentialScenarios.requiredJwtAttestationConfigurationIds
        }) {
            val ordinary = prepareFlow(client, general)
            val configurations = ordinary.resolvedOffer.issuerMetadata.credentialConfigurationsSupported
            assertEquals(null, configurations.getValue(general.credentialConfigurationId).proofTypesSupported!!["jwt"]!!.keyAttestationsRequired,
                "JWT key attestation should be optional for ${general.credentialConfigurationId}")
            val ordinaryProof = if (general.family == Issuer2CredentialFamily.JWT_VC_JSON) {
                val holderDid = DidJwkRegistrar().registerByKey(holder, DidJwkCreateOptions(KeyType.secp256r1)).did
                proof(holder, ordinary.nonce(), kid = "$holderDid#0", includeJwk = false)
            } else {
                proof(holder, ordinary.nonce())
            }
            val response = ordinary.request(ordinaryProof)
            assertEquals(HttpStatusCode.OK, response.status, "${general.credentialConfigurationId}: ${response.bodyAsText()}")
        }
        for (eudi in Issuer2CredentialScenarios.configured.filter {
            it.credentialConfigurationId in Issuer2CredentialScenarios.requiredJwtAttestationConfigurationIds
        }) {
            for (kind in listOf("missing", "untrusted", "valid")) {
                val flow = prepareFlow(client, eudi)
                assertEquals(listOf(eudi.credentialConfigurationId), flow.resolvedOffer.offer.credentialConfigurationIds)
                val configuration = flow.resolvedOffer.issuerMetadata.credentialConfigurationsSupported.getValue(eudi.credentialConfigurationId)
                assertTrue(configuration.proofTypesSupported!!["jwt"]!!.keyAttestationsRequired != null,
                    "JWT key attestation should be required for ${eudi.credentialConfigurationId}")
                if (eudi.credentialConfigurationId.endsWith("_eudi")) {
                    assertEquals(setOf("jwt"), configuration.proofTypesSupported!!.keys)
                    assertEquals(eudi.credentialConfigurationId, configuration.scope)
                }
                val nonce = flow.nonce()
                val now = Clock.System.now().epochSeconds
                val signer = if (kind == "untrusted") JWKKey.generate(KeyType.secp256r1) else attester
                val attestation = signer.signJws(buildJsonObject {
                    put("iat", now)
                    put("exp", now + 300)
                    put("nonce", nonce)
                    put("attested_keys", JsonArray(listOf(holder.getPublicKey().exportJWKObject())))
                }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("key-attestation+jwt")))
                val jwt = holder.signJws(buildJsonObject {
                    put("aud", flow.resolvedOffer.issuerMetadata.credentialIssuer)
                    put("iat", now)
                    put("nonce", nonce)
                }.toString().encodeToByteArray(), buildMap {
                    put("typ", JsonPrimitive("openid4vci-proof+jwt"))
                    put("jwk", holder.getPublicKey().exportJWKObject())
                    if (kind != "missing") put("key_attestation", JsonPrimitive(attestation))
                })
                val response = flow.request(Proofs(jwt = listOf(jwt)))
                if (kind == "valid") {
                    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                } else assertRejectedCredentialRequest(response)
            }
        }
    }

    private suspend fun HttpResponse.sdJwtHolderThumbprints() = body<JsonObject>().getValue("credentials").jsonArray.map {
        val jwt = it.jsonObject.getValue("credential").jsonPrimitive.content
        JWKKey.importJWK(requireNotNull(SDJwtVC.parse(jwt).holderKeyJWK).toString()).getOrThrow().getThumbprint()
    }

    private suspend fun prepareFlow(
        client: HttpClient,
        scenario: Issuer2CredentialScenario = Issuer2CredentialScenarios.identitySdJwt,
        runtimeOverrides: CredentialOfferRuntimeOverrides? = null,
    ): ProofTestFlow {
        val walletFlow = Issuer2WalletFlowDriver(client)
        val createdOffer = client.createWalletFlowCredentialOffer(
            scenario = scenario,
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            txCodeMode = Issuer2TxCodeMode.NONE,
            runtimeOverrides = runtimeOverrides,
        )
        val resolvedOffer = walletFlow.resolve(createdOffer)
        val tokenResponse = walletFlow.exchangePreAuthorizedCode(resolvedOffer, txCode = null)
        return ProofTestFlow(
            client = client,
            resolvedOffer = resolvedOffer,
            accessToken = tokenResponse.access_token,
            sessionId = createdOffer.offerId,
        )
    }

    private suspend fun proof(
        key: Key,
        nonce: String?,
        signingKey: Key = key,
        audience: JsonElement = JsonPrimitive("http://localhost/openid4vci"),
        issuedAt: Long = Clock.System.now().epochSeconds,
        type: String = "openid4vci-proof+jwt",
        kid: String? = null,
        includeJwk: Boolean = true,
        jwk: JsonObject? = null,
    ): Proofs {
        val payload = buildJsonObject {
            put("aud", audience)
            put("iat", issuedAt)
            nonce?.let { put("nonce", it) }
        }
        val header = buildJsonObject {
            put("typ", type)
            put("alg", key.keyType.jwsAlg)
            if (includeJwk) put("jwk", jwk ?: key.getPublicKey().exportJWKObject())
            kid?.let { put("kid", it) }
        }
        return Proofs(jwt = listOf(signingKey.signJws(payload.toString().encodeToByteArray(), header)))
    }

    private suspend fun assertRejectedCredentialRequest(
        response: HttpResponse,
        expectedError: String = CredentialErrorCodes.INVALID_PROOF,
    ) {
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals(expectedError, response.body<JsonObject>()["error"]?.jsonPrimitive?.content)
    }

    private fun withConflictingMalformedJwk(proofs: Proofs, key: Key): Proofs {
        val parts = proofs.jwt.orEmpty().single().split('.')
        val header = buildJsonObject {
            put("typ", "openid4vci-proof+jwt")
            put("alg", key.keyType.jwsAlg)
            put("kid", "did:example:holder#key-1")
            put("jwk", "invalid")
        }
        val encodedHeader = Base64.UrlSafe.encode(header.toString().encodeToByteArray()).trimEnd('=')
        return Proofs(jwt = listOf("$encodedHeader.${parts[1]}.${parts[2]}"))
    }
}

private data class ProofTestFlow(
    val client: HttpClient,
    val resolvedOffer: ResolvedCredentialOffer,
    val accessToken: String,
    val sessionId: String,
) {
    suspend fun nonce(): String =
        client.post(requireNotNull(resolvedOffer.issuerMetadata.nonceEndpoint))
            .body<JsonObject>()["c_nonce"]?.jsonPrimitive?.content
            ?: error("Nonce endpoint returned no c_nonce")

    suspend fun request(proofs: Proofs): HttpResponse =
        client.post(resolvedOffer.issuerMetadata.credentialEndpoint) {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                credentialRequest(
                    credentialConfigurationId = resolvedOffer.offer.credentialConfigurationIds.single(),
                    proofs = proofs,
                )
            )
        }
}
