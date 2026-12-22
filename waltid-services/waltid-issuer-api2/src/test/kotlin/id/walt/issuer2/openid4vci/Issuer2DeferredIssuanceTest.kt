package id.walt.issuer2.openid4vci

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.utils.JwsUtils.decodeJws
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.commons.config.ConfigManager
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.configurePlugins
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.service.openid4vci.OpenId4VciProtocolService
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import id.walt.issuer2.models.*
import id.walt.issuer2.service.openid4vci.IssuedCredentialCommitment
import id.walt.issuer2.testsupport.*
import id.walt.openid4vci.deferred.DeferredIssuanceConfig
import id.walt.openid4vci.metadata.issuer.BatchCredentialIssuance
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.IssuerStateMode
import id.walt.openid4vci.proofs.Proofs
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import id.walt.issuer2.service.openid4vci.CredentialProofKeyAcceptance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.json.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class Issuer2DeferredIssuanceTest {
    private suspend fun io.ktor.client.HttpClient.sessionJson(id: String): JsonObject = get("/issuer2/sessions/$id").body()
    @AfterEach fun clear() = clearIssuer2TestEnvironment()

    @Test fun pendingApprovalRefreshedTokenBatchAndConsumption() = testApplication {
        val attestation = createIssuer2ClientAttestationTestMaterial()
        val commitments = AtomicInteger()
        val scenario = Issuer2CredentialScenarios.identitySdJwt
        val schema = Json.parseToJsonElement("""{
            "required":["iss","cnf","vct","vct#integrity"],
            "properties":{"department":{"type":"string"},"jti":{"type":"string"},
                "employment":{"allOf":[
                    {"required":["title"],"properties":{"title":{"type":"string"}}},
                    {"properties":{"department":{"type":"string"}}}
                ]}}
        }""").jsonObject
        installIssuer2WithConfigFiles(
            credentialProofKeyCommitment = IssuedCredentialCommitment { _, _, _ ->
                commitments.incrementAndGet()
                true
            },
            configureServiceConfig = {
                it.copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig, batchCredentialIssuance = BatchCredentialIssuance(3), deferredIssuance = DeferredIssuanceConfig(17))
            },
            configureMetadataConfig = { config ->
                config.copy(sdJwtVcTypeMetadataConfiguration = config.sdJwtVcTypeMetadataConfiguration +
                    (scenario.credentialConfigurationId to id.walt.sdjwt.metadata.type.SdJwtVcTypeMetadataDraft04(schema = schema)))
            },
        )
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val example = Issuer2RequestExamples.PROFILE_PRE_AUTHORIZED_OFFER_BY_REFERENCE.copy(profileId = Issuer2CredentialScenarios.identitySdJwt.profileId)
        val inlineStatus = Json.parseToJsonElement("""{"status_list":{"idx":5,"uri":"https://example.com/status"}}""")
        val offer = client.createCredentialOffer(example.copy(
            deferred = true,
            runtimeOverrides = CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject {
                    put("status", inlineStatus)
                    put("jti", "approved-id")
                    putJsonObject("employment") { put("department", "Engineering"); put("title", 123) }
                },
                mapping = buildJsonObject { putJsonObject("employment") { put("title", "<uuid>") } },
            ),
        ))
        val resolved = wallet.resolve(offer)
        val endpoint = assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val configurationId = resolved.offer.credentialConfigurationIds.single()
        val firstProof = wallet.buildJwtProofs(resolved.issuerMetadata, configurationId, clientId = "issuer2-wallet-test")
        val secondProof = wallet.buildJwtProofs(resolved.issuerMetadata, configurationId, clientId = "issuer2-wallet-test")
        val response = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token); contentType(ContentType.Application.Json)
            setBody(credentialRequest(configurationId, Proofs(jwt = firstProof.jwt.orEmpty() + secondProof.jwt.orEmpty())))
        }
        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        val pending = response.body<JsonObject>()
        val transaction = pending.getValue("transaction_id").jsonPrimitive.content
        assertEquals(17, pending.getValue("interval").jsonPrimitive.int)
        assertNull(pending["credentials"])
        suspend fun poll(accessToken: String = token.access_token, id: String = transaction) = client.post(endpoint) {
            bearerAuth(accessToken); contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("transaction_id", id) })
        }
        assertEquals(HttpStatusCode.Accepted, poll().status)
        assertEquals(0, commitments.get())
        val deadline = client.sessionJson(offer.offerId).getValue("expiresAt")
        val complete = "/issuer2/credential-offers/${offer.offerId}/deferred/complete"
        for (invalidClaims in listOf(
            buildJsonObject { putJsonObject("employment") { put("department", 123) } },
            buildJsonObject { put("jti", 123) },
        )) {
            val decision = client.post(complete) {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { putJsonObject("runtimeOverrides") { put("credentialData", invalidClaims) } })
            }
            assertEquals(HttpStatusCode.BadRequest, decision.status, decision.bodyAsText())
            assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        }
        val corrected = buildJsonObject {
            putJsonObject("runtimeOverrides") {
                putJsonObject("credentialData") {
                    put("department", "Finance")
                    put("jti", "corrected-id")
                    putJsonObject("employment") { put("department", "Operations") }
                }
            }
        }
        repeat(2) {
            val decision = client.post(complete) {
                contentType(ContentType.Application.Json)
                setBody(corrected)
            }
            assertEquals(HttpStatusCode.NoContent, decision.status, decision.bodyAsText())
        }
        assertEquals(HttpStatusCode.Conflict, client.post(complete) {
            contentType(ContentType.Application.Json)
            setBody("""{"runtimeOverrides":{"credentialData":{"department":"Sales"}}}""")
        }.status)
        val approved = client.sessionJson(offer.offerId)
        assertEquals("ACTIVE", approved["status"]?.jsonPrimitive?.content ?: "ACTIVE")
        assertEquals("READY", approved.getValue("deferredStatus").jsonPrimitive.content)
        assertNull(approved["deferredState"])
        assertNull(approved["issuedCredentialFormat"])
        assertEquals(HttpStatusCode.Conflict, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/deny").status)
        val refreshed = wallet.refreshAccessToken(resolved, assertNotNull(token.refresh_token))
        assertEquals(deadline, client.sessionJson(offer.offerId).getValue("expiresAt"))
        val polls = kotlinx.coroutines.coroutineScope { (1..4).map { async { poll(refreshed.access_token) } }.awaitAll() }
        val issued = polls.single { it.status == HttpStatusCode.OK }
        assertEquals(1, commitments.get())
        val credentials = issued.body<JsonObject>().getValue("credentials").jsonArray
        assertEquals(2, credentials.size)
        credentials.forEach {
            val credential = id.walt.sdjwt.SDJwt.parse(it.jsonObject.getValue("credential").jsonPrimitive.content)
            assertEquals(JsonPrimitive("Finance"), credential.fullPayload["department"])
            assertEquals(inlineStatus, credential.fullPayload["status"])
            val employment = credential.fullPayload.getValue("employment").jsonObject
            assertEquals(JsonPrimitive("Operations"), employment["department"])
            assertTrue(employment.getValue("title").jsonPrimitive.isString)
            assertEquals(JsonPrimitive("corrected-id"), credential.fullPayload["jti"])
        }
        assertEquals("SUCCESSFUL", client.sessionJson(offer.offerId).getValue("status").jsonPrimitive.content)
        assertEquals("invalid_transaction_id", poll().body<JsonObject>().getValue("error").jsonPrimitive.content)
        assertEquals("invalid_transaction_id", poll(id = "unknown").body<JsonObject>().getValue("error").jsonPrimitive.content)
        assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete").status)
        assertEquals(HttpStatusCode.Unauthorized, poll(accessToken = "invalid").status)
    }

    @Test fun completionValidatesTheEntireSavedOfferBeforeWriting() = testApplication {
        val sd = Issuer2CredentialScenarios.identitySdJwt
        val mdl = Issuer2CredentialScenarios.isoMdl
        val schema = Json.parseToJsonElement("""{"required":["iss","cnf","vct","vct#integrity"],"properties":{"department":{"type":"string"}}}""").jsonObject
        installIssuer2WithConfigFiles(configureMetadataConfig = { config ->
            config.copy(sdJwtVcTypeMetadataConfiguration = config.sdJwtVcTypeMetadataConfiguration +
                (sd.credentialConfigurationId to id.walt.sdjwt.metadata.type.SdJwtVcTypeMetadataDraft04(schema = schema)))
        })
        val client = apiClient()
        suspend fun offer(vararg ids: String) = client.createCredentialOffer(MultiCredentialOfferCreateRequest(
            ids.map { CredentialOfferCredential(it) }, AuthenticationMethod.PRE_AUTHORIZED, deferred = true,
        )).offerId
        val id = offer(sd.profileId, mdl.profileId)
        suspend fun complete(session: String, body: JsonObject) = client.post("/issuer2/credential-offers/$session/deferred/complete") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        suspend fun authorizedOffer() = client.createCredentialOffer(MultiCredentialOfferCreateRequest(
            listOf(CredentialOfferCredential(sd.profileId, CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject { put("department", 123) },
                idTokenClaimsMapping = mapOf("$.department" to "$.department"),
            ))),
            AuthenticationMethod.AUTHORIZED, deferred = true,
        )).offerId
        val authorized = authorizedOffer()
        assertEquals(HttpStatusCode.BadRequest, complete(authorized, buildJsonObject {
            putJsonObject("runtimeOverrides") { putJsonObject("credentialData") { put("department", 123) } }
        }).status)
        assertEquals("PENDING", client.getSession(authorized).deferredStatus?.name)
        val corrected = complete(authorized, buildJsonObject {
            putJsonObject("runtimeOverrides") { putJsonObject("credentialData") { put("department", "Finance") } }
        })
        assertEquals(HttpStatusCode.NoContent, corrected.status, corrected.bodyAsText())
        val correctedSession = client.getSession(authorized)
        assertEquals("READY", correctedSession.deferredStatus?.name)
        assertEquals(JsonPrimitive("Finance"), correctedSession.issuanceRequests.single().credentialData["department"])
        val untouched = authorizedOffer()
        assertEquals(HttpStatusCode.NoContent, complete(untouched, buildJsonObject {
            putJsonObject("runtimeOverrides") { putJsonObject("credentialData") { put("team", "Finance") } }
        }).status)
        fun targeted(vararg entries: Pair<String, String>) = buildJsonObject {
            putJsonArray("credentials") {
                entries.forEach { (profile, patch) -> add(buildJsonObject {
                    put("profileId", profile)
                    put("runtimeOverrides", Json.parseToJsonElement(patch))
                }) }
            }
        }
        val finance = """{"credentialData":{"department":"Finance"}}"""
        val invalid = listOf(
            Issuer2RequestExamples.DEFERRED_COMPLETION, targeted("unknown" to finance),
            targeted(sd.profileId to finance, sd.profileId to finance),
            targeted(sd.profileId to finance, mdl.profileId to """{"selectiveDisclosure":null}"""),
            targeted(sd.profileId to finance, mdl.profileId to """{"credentialData":{"missingNamespace":true}}"""),
            targeted(sd.profileId to finance, mdl.profileId to """{"msoData":{"expectedUpdate":"invalid"}}"""),
            targeted(sd.profileId to """{"subjectId":null}"""), targeted(sd.profileId to """{"idTokenClaimsMapping":{}}"""),
            targeted(sd.profileId to """{"unknown":true}"""), targeted(sd.profileId to """{"msoData":{}}"""),
            targeted(sd.profileId to """{"credentialData":{"department":5}}"""),
            targeted(sd.profileId to """{"credentialData":{"display":[{"locale":"en"}]}}"""),
            targeted(sd.profileId to """{"credentialStatus":{"status_list":{"idx":-1,"uri":"https://example.com/status"}}}"""),
            targeted(sd.profileId to """{"issuerKey":{"type":"unknown"}}"""),
            targeted(sd.profileId to """{"x5Chain":["invalid"]}"""),
            targeted(sd.profileId to """{"notifications":{"webhook":{"url":"https://example.com/event"}}}"""),
        )
        invalid.forEach { assertEquals(HttpStatusCode.BadRequest, complete(id, it).status, it.toString()) }
        val pending = client.getSession(id)
        assertEquals("PENDING", pending.deferredStatus?.name)
        assertTrue(pending.issuanceRequests.none { "department" in it.credentialData })
        val approved = complete(id, targeted(sd.profileId to finance))
        assertEquals(HttpStatusCode.NoContent, approved.status, approved.bodyAsText())
        assertNull(client.sessionJson(id)["deferredCompletion"])
        val repeated = offer(sd.profileId, sd.profileId)
        assertEquals(HttpStatusCode.BadRequest, complete(repeated, targeted(sd.profileId to finance)).status)
        assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/$repeated/deferred/complete").status)
    }

    @Test fun rejectsForbiddenNestedApprovalMemberThenIssuesAfterCorrection() = testApplication {
        loadIssuer2ConfigFiles()
        val scenario = Issuer2CredentialScenarios.identitySdJwt
        val schema = Json.parseToJsonElement("""{"properties":{"employment":{"type":"object","properties":{"title":{"type":"string"}},"required":["title"],"patternProperties":{"^team_":{"type":"string"},"_primary$":{"minLength":3}},"additionalProperties":false,"maxProperties":3},"assignment":{"type":"object","properties":{"title":{"type":"string"}},"required":["title"],"additionalProperties":{"type":"string"}}}}""").jsonObject
        val metadata = ConfigManager.getConfig<id.walt.issuer2.config.Issuer2MetadataConfig>()
        val attestation = createIssuer2ClientAttestationTestMaterial()
        val config = ConfigManager.getConfig<id.walt.issuer2.config.Issuer2ServiceConfig>()
            .copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig)
        val module = Issuer2Module(config, metadata.copy(
            sdJwtVcTypeMetadataConfiguration = metadata.sdJwtVcTypeMetadataConfiguration +
                (scenario.credentialConfigurationId to id.walt.sdjwt.metadata.type.SdJwtVcTypeMetadataDraft04(schema = schema)),
        ), ConfigManager.getConfig())
        val controller = module.openId4VciController
        val protocol = controller.javaClass.getDeclaredField("protocolService").let {
            it.isAccessible = true
            it.get(controller) as OpenId4VciProtocolService
        }
        application {
            install(ContentNegotiation) { json(issuer2TestJson) }
            installIssuer2AuthenticationForTests()
            configurePlugins()
            monitor.subscribe(ApplicationStopped) { module.close() }
            routing {
                module.managementController.register(this)
                controller.register(this)
            }
        }
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val offer = client.createCredentialOffer(CredentialOfferCreateRequest(
            profileId = scenario.profileId,
            authMethod = AuthenticationMethod.AUTHORIZED,
            deferred = true,
            runtimeOverrides = CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject {
                    putJsonObject("employment") { put("title", 123) }
                    putJsonObject("assignment") { put("title", 123) }
                },
                idTokenClaimsMapping = mapOf("$.sub" to "$.employment.title", "$.given_name" to "$.assignment.title"),
            ),
        ))
        suspend fun approve(vararg claims: Pair<String, JsonObject>) = client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                putJsonObject("runtimeOverrides") { putJsonObject("credentialData") { claims.forEach { (name, members) -> put(name, members) } } }
            })
        }
        assertEquals(HttpStatusCode.BadRequest, approve("employment" to buildJsonObject { put("unexpected", true) }).status)
        assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        for (invalidValue in listOf(JsonPrimitive(123), JsonPrimitive("X"))) {
            assertEquals(HttpStatusCode.BadRequest, approve("employment" to buildJsonObject { put("team_primary", invalidValue) }).status)
            assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        }
        val extra = approve("assignment" to buildJsonObject { put("department", 123) })
        assertEquals(HttpStatusCode.BadRequest, extra.status, extra.bodyAsText())
        assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        val oversized = approve("employment" to buildJsonObject {
            listOf("team_a", "team_b", "team_c", "team_d").forEach { put(it, "Platform") }
        })
        assertEquals(HttpStatusCode.BadRequest, oversized.status, oversized.bodyAsText())
        assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        val approved = approve(
            "employment" to buildJsonObject { put("team_primary", "Platform") },
            "assignment" to buildJsonObject { put("department", "Finance") },
        )
        assertEquals(HttpStatusCode.NoContent, approved.status, approved.bodyAsText())

        val resolved = wallet.resolve(offer)
        val login = wallet.startAuthorizationCodeFlowWithIssuerState(offer, resolved, scenario)
        protocol.processExternalLoginInterception("https://idp.example/authorize?state=nested-approval", login.substringAfter("/external_login/"), "login")
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"Engineer","given_name":"Engineering"}""".encodeToByteArray())
        val result = protocol.processExternalAuthorizationCallback("nested-approval", idToken, "callback")
        val token = wallet.exchangeAuthorizationCode(resolved, assertNotNull(result.parameters["code"]))
        val response = wallet.requestCredential(resolved, token.access_token, scenario.credentialConfigurationId)
        val issued = response.getValue("credentials").jsonArray.single().jsonObject.getValue("credential").jsonPrimitive.content
        val claims = id.walt.sdjwt.SDJwt.parse(issued).fullPayload
        assertEquals(buildJsonObject { put("title", "Engineer"); put("team_primary", "Platform") }, claims["employment"])
        assertEquals(buildJsonObject { put("title", "Engineering"); put("department", "Finance") }, claims["assignment"])
    }

    @Test fun approvalWinsRaceWithFirstProof() = checkProofKeyDecisionRace(approveFirst = true)

    @Test fun approvalRespectsAlreadyAcceptedProof() = checkProofKeyDecisionRace(approveFirst = false)

    private fun checkProofKeyDecisionRace(approveFirst: Boolean) = testApplication {
        val acceptanceStarted = CompletableDeferred<Unit>()
        val resumeAcceptance = CompletableDeferred<Unit>()
        val attestation = createIssuer2ClientAttestationTestMaterial()
        installIssuer2WithConfigFiles(
            credentialProofKeyAcceptance = CredentialProofKeyAcceptance { _, _ ->
                acceptanceStarted.complete(Unit)
                if (approveFirst) resumeAcceptance.await()
                true
            },
            configureServiceConfig = { it.copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig) },
        )
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val sd = Issuer2CredentialScenarios.identitySdJwt
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_DEFERRED_OFFER.copy(profileId = sd.profileId))
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, null)
        suspend fun proof() = wallet.buildJwtProofs(resolved.issuerMetadata, sd.credentialConfigurationId,
            includeDidInProof = false, clientId = "issuer2-wallet-test")
        suspend fun issue(proofs: Proofs) = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token)
            contentType(ContentType.Application.Json)
            setBody(credentialRequest(sd.credentialConfigurationId, proofs))
        }
        suspend fun approve(proofs: Proofs) = client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                putJsonObject("runtimeOverrides") {
                    put("expectedCredentialProofKeyJwk", proofs.jwt!!.single().decodeJws().header.getValue("jwk"))
                }
            })
        }
        val first = proof()
        val second = proof()
        if (approveFirst) {
            coroutineScope {
                val inFlight = async { issue(first) }
                try {
                    withTimeout(10_000) { acceptanceStarted.await() }
                    assertEquals(HttpStatusCode.NoContent, approve(second).status)
                } finally {
                    resumeAcceptance.complete(Unit)
                }
                val rejected = inFlight.await()
                assertEquals(HttpStatusCode.BadRequest, rejected.status)
                assertEquals("invalid_proof", rejected.body<JsonObject>().getValue("error").jsonPrimitive.content)
            }
            assertEquals(HttpStatusCode.OK, issue(second).status)
        } else {
            val pending = issue(first)
            assertEquals(HttpStatusCode.Accepted, pending.status)
            val transactionId = pending.body<JsonObject>().getValue("transaction_id")
            assertEquals(HttpStatusCode.BadRequest, approve(second).status)
            assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
            assertEquals(HttpStatusCode.NoContent, approve(first).status)
            val collected = client.post(assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)) {
                bearerAuth(token.access_token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("transaction_id", transactionId) })
            }
            assertEquals(HttpStatusCode.OK, collected.status)
        }
    }

    @Test fun approvalValidatesAndIssuesTheEffectiveStatusForEachFormat() = testApplication {
        val attestation = createIssuer2ClientAttestationTestMaterial()
        installIssuer2WithConfigFiles(
            configureServiceConfig = { it.copy(baseUrl = "https://localhost", clientAuthenticationConfig = attestation.clientAuthenticationConfig) },
            configureProfilesConfig = { config ->
                config.copy(profiles = config.profiles + ("hotelReservation" to
                    config.profiles.getValue("hotelReservation").copy(issuerDid = null, x5Chain = null)))
            },
        )
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val sd = Issuer2CredentialScenarios.identitySdJwt
        val offer = client.createCredentialOffer(MultiCredentialOfferCreateRequest(
            listOf(CredentialOfferCredential(sd.profileId), CredentialOfferCredential("hotelReservation")),
            AuthenticationMethod.PRE_AUTHORIZED, deferred = true,
        ))
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, null)
        val sdStatus = Json.parseToJsonElement("""{"status_list":{"idx":7,"uri":"https://example.com/status"}}""")
        val w3cStatus = requireNotNull(Issuer2RequestExamples.PROFILE_PRE_AUTHORIZED_OFFER_WITH_SHARED_W3C_STATUS
            .runtimeOverrides?.credentialStatus).jsonObject
        fun entry(profile: String, claim: String, value: JsonElement, dedicated: JsonElement? = null) =
            DeferredOfferCompletion.Entry(profile, buildJsonObject {
                putJsonObject("credentialData") { put(claim, value) }
                dedicated?.let { put("credentialStatus", it) }
            })
        suspend fun approve(sdEntry: DeferredOfferCompletion.Entry, w3cEntry: DeferredOfferCompletion.Entry) =
            client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete") {
                contentType(ContentType.Application.Json)
                setBody(DeferredOfferCompletion(credentials = listOf(sdEntry, w3cEntry)))
            }
        val w3cConfig = "HotelReservation_jwt_vc_json"
        val proof = wallet.buildJwtProofs(resolved.issuerMetadata, w3cConfig)
        val accepted = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token); contentType(ContentType.Application.Json)
            setBody(credentialRequest(w3cConfig, proof))
        }
        assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
        val transaction = accepted.body<JsonObject>().getValue("transaction_id")
        val validSd = entry(sd.profileId, "status", sdStatus)
        val validW3c = entry("hotelReservation", "credentialStatus", w3cStatus)
        val invalidSd = Json.parseToJsonElement("""{"status_list":{"idx":-1,"uri":"https://example.com/status"}}""")
        for (invalidField in listOf("statusListIndex" to JsonPrimitive(94567), "statusPurpose" to JsonPrimitive(true))) {
            val status = JsonObject(w3cStatus + invalidField)
            val rejected = approve(validSd, entry("hotelReservation", "credentialStatus", status))
            assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
            assertEquals("PENDING", client.getSession(offer.offerId).deferredStatus?.name)
        }
        val invalidW3c = entry("hotelReservation", "credentialStatus", JsonNull)
        assertEquals(HttpStatusCode.BadRequest, approve(validSd, invalidW3c).status)
        assertEquals(HttpStatusCode.BadRequest, approve(entry(sd.profileId, "status", invalidSd), validW3c).status)
        val pending = client.getSession(offer.offerId)
        assertEquals("PENDING", pending.deferredStatus?.name)
        assertTrue(pending.issuanceRequests.none { "status" in it.credentialData || "credentialStatus" in it.credentialData })
        val approved = approve(entry(sd.profileId, "status", invalidSd, sdStatus), validW3c)
        assertEquals(HttpStatusCode.NoContent, approved.status, approved.bodyAsText())
        suspend fun collect(configuration: String): String =
            wallet.requestCredential(resolved, token.access_token, configuration)
                .getValue("credentials").jsonArray.single().jsonObject.getValue("credential").jsonPrimitive.content
        assertEquals(sdStatus, id.walt.sdjwt.SDJwt.parse(collect(sd.credentialConfigurationId)).fullPayload["status"])
        val issued = client.post(assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)) {
            bearerAuth(token.access_token); contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("transaction_id", transaction) })
        }
        assertEquals(HttpStatusCode.OK, issued.status, issued.bodyAsText())
        val payload = issued.body<JsonObject>().getValue("credentials").jsonArray.single().jsonObject
            .getValue("credential").jsonPrimitive.content.decodeJws().payload
        assertEquals(w3cStatus, (payload["vc"]?.jsonObject ?: payload)["credentialStatus"])
    }

    @Test fun walletCollectsWithApprovedSigningKeyAndCertificateChain() = testApplication {
        val attestation = createIssuer2ClientAttestationTestMaterial()
        installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig) })
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_DEFERRED_OFFER.copy(
            profileId = Issuer2CredentialScenarios.identitySdJwt.profileId,
        ))
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val issuerKey = JWKKey.generate(KeyType.secp256r1)
        val caKey = JWKKey.generate(KeyType.secp256r1)
        val intermediateKey = JWKKey.generate(KeyType.secp256r1)
        suspend fun approve(limit: Int, signingKey: JWKKey): io.ktor.client.statement.HttpResponse {
            val ca = X509CertificateUtil.createSelfSignedCertificate(caKey) {
                subjectDn = "CN=Issuing CA"
                extensionBasicConstraints {
                    cA = true
                    pathLenConstraint = limit
                }
            }
            val intermediate = X509CertificateUtil.createCertificate(caKey, ca) {
                subjectDn = "CN=Intermediate"
                subjectPublicKey(intermediateKey)
                extensionBasicConstraints { cA = true }
            }
            val leaf = X509CertificateUtil.createCertificate(intermediateKey, intermediate) {
                subjectDn = "CN=Credential signer"
                subjectPublicKey(issuerKey)
            }
            return client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { putJsonObject("runtimeOverrides") {
                    put("issuerKey", KeySerialization.serializeKeyToJson(signingKey))
                    putJsonArray("x5Chain") { listOf(leaf, intermediate, ca).forEach { add(it.encodedPem) } }
                } })
            }
        }
        assertEquals(HttpStatusCode.BadRequest, approve(0, issuerKey).status)
        assertEquals(HttpStatusCode.BadRequest, approve(1, caKey).status)
        val approved = approve(1, issuerKey)
        assertEquals(HttpStatusCode.NoContent, approved.status, approved.bodyAsText())
        val response = wallet.requestCredential(resolved, token.access_token)
        val compact = response.getValue("credentials").jsonArray.single().jsonObject.getValue("credential").jsonPrimitive.content.substringBefore('~')
        assertTrue(issuerKey.getPublicKey().verifyJws(compact).isSuccess)
    }

    @Test fun encryptedInitialRequestAndDeferredCollectionUseWalletEncryption() = testApplication {
        val issuerKey = id.walt.crypto.keys.jwk.JWKKey.generate(id.walt.crypto.keys.KeyType.secp256r1)
        var walletKey = id.walt.crypto.keys.jwk.JWKKey.generate(id.walt.crypto.keys.KeyType.secp256r1)
        val encryptionKey = id.walt.crypto.keys.KeySerialization.serializeKey(issuerKey)
        installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(credentialEncryptionKey = encryptionKey) })
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_DEFERRED_OFFER)
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, null)
        val configuration = resolved.offer.credentialConfigurationIds.single()
        suspend fun encryption() = buildJsonObject {
            put("jwk", JsonObject(walletKey.getPublicKey().exportJWKObject() + mapOf(
                "alg" to JsonPrimitive("ECDH-ES"), "use" to JsonPrimitive("enc"),
            )))
            put("enc", "A128GCM")
        }
        suspend fun encryptedPost(endpoint: String, payload: JsonObject): Pair<HttpStatusCode, JsonObject> {
            val jwe = id.walt.crypto.utils.JweUtils.toJWE(
                JsonObject(payload + ("credential_response_encryption" to encryption())),
                issuerKey.getPublicKey().exportJWK(), "ECDH-ES", "A128GCM",
                headerParams = mapOf("kid" to JsonPrimitive(issuerKey.getKeyId())),
            )
            val response = client.post(endpoint) {
                bearerAuth(token.access_token); contentType(ContentType.parse("application/jwt")); setBody(jwe)
            }
            assertEquals("no-store", response.headers["Cache-Control"])
            assertEquals("application/jwt", response.contentType()?.withoutParameters()?.toString(), response.bodyAsText())
            return response.status to id.walt.crypto.utils.JweUtils.parseJWE(response.bodyAsText(), walletKey.exportJWK()).payload
        }
        val credentialPayload = credentialRequest(configuration, wallet.buildJwtProofs(resolved.issuerMetadata, configuration))
        val pending = encryptedPost(resolved.issuerMetadata.credentialEndpoint, credentialPayload)
        assertEquals(HttpStatusCode.Accepted, pending.first)
        walletKey = id.walt.crypto.keys.jwk.JWKKey.generate(id.walt.crypto.keys.KeyType.secp256r1)
        val retry = encryptedPost(resolved.issuerMetadata.credentialEndpoint, credentialPayload)
        assertEquals(HttpStatusCode.Accepted, retry.first)
        assertEquals(pending.second.getValue("transaction_id"), retry.second.getValue("transaction_id"))
        val poll = buildJsonObject { put("transaction_id", pending.second.getValue("transaction_id")) }
        val endpoint = assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)
        assertEquals(HttpStatusCode.Accepted, encryptedPost(endpoint, poll).first)
        assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete").status)
        val issued = encryptedPost(endpoint, poll)
        assertEquals(HttpStatusCode.OK, issued.first)
        assertTrue(issued.second.getValue("credentials").jsonArray.isNotEmpty())
    }

    @Test fun completionBeforeCredentialRequestIssuesImmediately() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_DEFERRED_OFFER)
        assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete").status)
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val response = wallet.requestCredential(resolved, token.access_token)
        assertNotNull(response["credentials"])
        assertEquals("SUCCESSFUL", client.sessionJson(offer.offerId).getValue("status").jsonPrimitive.content)
    }

    @Test fun denialAndManagementConflicts() = testApplication {
        val attestation = createIssuer2ClientAttestationTestMaterial()
        installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig) })
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val ordinary = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_PRE_AUTHORIZED_OFFER_BY_REFERENCE)
        assertEquals(HttpStatusCode.Conflict, client.post("/issuer2/credential-offers/${ordinary.offerId}/deferred/complete").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/issuer2/credential-offers/missing/deferred/complete").status)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_DEFERRED_OFFER)
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val configuration = resolved.offer.credentialConfigurationIds.single()
        // Invalid proof never creates a continuation.
        val invalid = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token); contentType(ContentType.Application.Json)
            setBody(credentialRequest(configuration, Proofs(jwt = listOf("invalid"))))
        }
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        val proof = wallet.buildJwtProofs(resolved.issuerMetadata, configuration, clientId = "issuer2-wallet-test")
        val pending = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token); contentType(ContentType.Application.Json)
            setBody(credentialRequest(configuration, proof))
        }.body<JsonObject>()
        repeat(2) { assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/deny").status) }
        assertEquals(HttpStatusCode.Conflict, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete").status)
        val refreshed = wallet.refreshAccessToken(resolved, assertNotNull(token.refresh_token))
        val denied = client.post(assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)) {
            bearerAuth(refreshed.access_token); contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("transaction_id", pending.getValue("transaction_id")) })
        }
        assertEquals("credential_request_denied", denied.body<JsonObject>().getValue("error").jsonPrimitive.content)
        assertEquals("UNSUCCESSFUL", client.sessionJson(offer.offerId).getValue("status").jsonPrimitive.content)
        assertEquals("DENIED", client.sessionJson(offer.offerId).getValue("deferredStatus").jsonPrimitive.content)
    }

    @Test fun multipleTransactionsRespectRefreshNarrowingAndPartialCollection() = testApplication {
        val attestation = createIssuer2ClientAttestationTestMaterial()
        installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(clientAuthenticationConfig = attestation.clientAuthenticationConfig) })
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client, attestationAssembler = attestation.attestationAssembler)
        val scenarios = listOf(Issuer2CredentialScenarios.identitySdJwt, Issuer2CredentialScenarios.isoMdl)
        val offer = client.createCredentialOffer(MultiCredentialOfferCreateRequest(
            scenarios.map { CredentialOfferCredential(it.profileId) }, AuthenticationMethod.PRE_AUTHORIZED, deferred = true,
        ))
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, null)
        val transactions = scenarios.map { scenario ->
            val proof = wallet.buildJwtProofs(resolved.issuerMetadata, scenario.credentialConfigurationId, clientId = "issuer2-wallet-test")
            val response = client.post(resolved.issuerMetadata.credentialEndpoint) {
                bearerAuth(token.access_token); contentType(ContentType.Application.Json)
                setBody(credentialRequest(scenario.credentialConfigurationId, proof))
            }
            assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
            response.body<JsonObject>().getValue("transaction_id").jsonPrimitive.content
        }
        val narrowed = wallet.refreshAccessToken(resolved, assertNotNull(token.refresh_token), mapOf(
            "authorization_details" to buildJsonArray { add(buildJsonObject {
                put("type", "openid_credential"); put("credential_configuration_id", scenarios.first().credentialConfigurationId)
            }) }.toString(),
        ))
        suspend fun poll(id: String, accessToken: String) = client.post(assertNotNull(resolved.issuerMetadata.deferredCredentialEndpoint)) {
            bearerAuth(accessToken); contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("transaction_id", id) })
        }
        assertEquals("invalid_transaction_id", poll(transactions[1], narrowed.access_token).body<JsonObject>().getValue("error").jsonPrimitive.content)
        assertEquals(HttpStatusCode.NoContent, client.post("/issuer2/credential-offers/${offer.offerId}/deferred/complete").status)
        assertEquals(HttpStatusCode.OK, poll(transactions[0], narrowed.access_token).status)
        assertEquals(id.walt.issuer2.domain.IssuanceSessionStatus.ACTIVE, client.getSession(offer.offerId).status)
        assertEquals(HttpStatusCode.OK, poll(transactions[1], token.access_token).status)
        assertEquals(id.walt.issuer2.domain.IssuanceSessionStatus.SUCCESSFUL, client.getSession(offer.offerId).status)
    }

    @Test fun deferredAuthorizationCodeOffersKeepOriginalAssociation() {
        val request = CredentialOfferCreateRequest("profile", AuthenticationMethod.AUTHORIZED, deferred = true)
        assertNull(request.issuerStateMode)
        assertFailsWith<IllegalArgumentException> { request.copy(issuerStateMode = IssuerStateMode.OMIT) }
        assertFailsWith<IllegalArgumentException> {
            MultiCredentialOfferCreateRequest(listOf(CredentialOfferCredential("profile")), AuthenticationMethod.AUTHORIZED, issuerStateMode = IssuerStateMode.OMIT, deferred = true)
        }
    }
}
