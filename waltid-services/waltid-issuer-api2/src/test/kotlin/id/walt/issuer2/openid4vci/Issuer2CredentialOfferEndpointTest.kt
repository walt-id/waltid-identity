@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.issuer2.openid4vci

import id.walt.cose.coseCompliantCbor
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import id.walt.commons.config.ConfigManager
import id.walt.commons.config.WaltConfig
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.web.modules.AuthenticationServiceModule
import id.walt.commons.web.plugins.configureStatusPages
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.config.AuthenticationServiceConfig
import id.walt.issuer2.config.CredentialProfileConfig
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.config.registerIssuer2ConfigDecoders
import id.walt.issuer2.configurePlugins
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.models.CredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferCreateResponse
import id.walt.issuer2.models.CredentialOfferRuntimeOverrides
import id.walt.issuer2.domain.CredentialProfile
import id.walt.issuer2.repository.ConfiguredIssuanceSessionRepository
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.testsupport.getSession
import id.walt.issuer2.issuer2Module
import id.walt.issuer2.testsupport.listSessions
import id.walt.issuer2.notifications.IssuanceNotifications
import id.walt.issuer2.testsupport.Issuer2TestNotificationServer
import id.walt.ktornotifications.core.KtorSessionNotifications.WebhookRetryPolicy
import id.walt.issuer2.web.plugins.issuer2AuthenticationPluginAmendment
import id.walt.mdoc.schema.JsonElementToCborMappingConfig
import id.walt.mdoc.schema.JsonStringToCborMappingConfig
import id.walt.mdoc.schema.StringToCborTypeConversion
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.offers.CredentialOfferValueMode
import id.walt.openid4vci.offers.IssuerStateMode
import id.walt.openid4vci.offers.TxCode
import id.walt.mdoc.issuance.MsoData
import id.walt.sdjwt.SDMap
import id.waltid.openid4vci.wallet.offer.CredentialOfferParser
import io.klogging.Level
import io.klogging.config.ANSI_INFO
import io.klogging.config.loggingConfiguration
import io.klogging.rendering.RENDER_SIMPLE
import io.klogging.sending.SendString
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class Issuer2CredentialOfferEndpointTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }

    @AfterEach
    fun clearConfig() {
        configFiles.forEach { (id, _) -> System.clearProperty("config.file.$id") }
        ConfigManager.preclear()
        FeatureManager.preclear()
    }

    @Test
    fun shouldAcceptLegacyJsonAndReturnTheLegacyReceipt() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val response = client.post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody("""{"profileId":"$OPEN_BADGE_PROFILE_ID","authMethod":"PRE_AUTHORIZED"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val receipt = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(OPEN_BADGE_PROFILE_ID, receipt["profileId"]?.jsonPrimitive?.content)
        assertEquals(setOf("offerId", "profileId", "authMethod", "expiresAt", "credentialOffer"), receipt.keys)
        assertTrue(receipt.getValue("expiresAt").jsonPrimitive.content.toLong() > Clock.System.now().toEpochMilliseconds())
        assertNotNull(CredentialOfferParser.parseCredentialOfferUrl(receipt.getValue("credentialOffer").jsonPrimitive.content).credentialOfferUri)
    }

    @Test
    fun shouldReturnTheArrayReceiptForOneOrMoreEntries() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        for (profileIds in listOf(listOf(OPEN_BADGE_PROFILE_ID), listOf(OPEN_BADGE_PROFILE_ID, IDENTITY_SD_JWT_PROFILE_ID))) {
            val entries = profileIds.joinToString(",") { """{"profileId":"$it"}""" }
            val response = client.post("/issuer2/credential-offers") {
                contentType(ContentType.Application.Json)
                setBody("""{"credentials":[$entries],"authMethod":"PRE_AUTHORIZED","valueMode":"BY_VALUE"}""")
            }
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val receipt = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(setOf("offerId", "authMethod", "expiresAt", "credentialOffer"), receipt.keys)
            val offer = assertNotNull(CredentialOfferParser.parseCredentialOfferUrl(receipt.getValue("credentialOffer").jsonPrimitive.content).credentialOffer)
            assertEquals(profileIds.size, offer.credentialConfigurationIds.size)
        }
    }

    @Test
    fun malformedOfferDoesNotDiscloseSubmittedValues() = testApplication {
        installIssuer2WithConfigFiles()
        val response = apiClient().post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody("""{"profileId":"example","authMethod":"PRIVATE_OFFER_VALUE"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val message = response.bodyAsText()
        assertFalse("PRIVATE_OFFER_VALUE" in message, message)
    }

    @Test
    fun shouldRejectInvalidOrConflictingContractSelectors() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val entry = """{"profileId":"$OPEN_BADGE_PROFILE_ID"}"""
        val invalidFields = listOf(
            "", "\"profileId\":null,", "\"profileId\":42,", "\"profileId\":\"\",",
            "\"credentials\":null,", "\"credentials\":{},", "\"credentials\":[],",
            """"profileId":"$OPEN_BADGE_PROFILE_ID","credentials":null,""",
            """"profileId":null,"credentials":[$entry],""",
            """"profileId":"$OPEN_BADGE_PROFILE_ID","credentials":[$entry],""",
            """"credentials":[$entry],"runtimeOverrides":null,""",
            """"credentials":[$entry],"runtimeOverrides":{},""",
        )
        for (fields in invalidFields) {
            val body = """{$fields"authMethod":"PRE_AUTHORIZED"}"""
            val response = client.post("/issuer2/credential-offers") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
        }
    }

    @Test
    fun rejectsUnboundedPreAuthorizedOffersForBothRequestFormats() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val selectors = listOf(
            """"profileId":"$OPEN_BADGE_PROFILE_ID"""",
            """"credentials":[{"profileId":"$OPEN_BADGE_PROFILE_ID"}]""",
        )
        for (selector in selectors) {
            for (lifetime in listOf(-1, 301)) {
                val response = client.post("/issuer2/credential-offers") {
                    contentType(ContentType.Application.Json)
                    setBody("""{$selector,"authMethod":"PRE_AUTHORIZED","expiresInSeconds":$lifetime}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                assertTrue(response.bodyAsText().contains("Pre-authorized code lifetime"))
            }
        }
    }

    @Test
    fun authorizedOfferModesAndOverridesMatchAcrossRequestFormats() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        // Use literal JSON so missing and explicit null remain distinct on the wire.
        for (mode in listOf(null, "null", "\"OMIT\"", "\"INCLUDE\"")) {
            for (batch in listOf(false, true)) {
                for (valueMode in CredentialOfferValueMode.entries) {
                    for (withOverrides in listOf(false, true)) {
                        val overrides = if (withOverrides) ",\"runtimeOverrides\":{}" else ""
                        val selection = if (batch) {
                            """"credentials":[{"profileId":"$OPEN_BADGE_PROFILE_ID"},{"profileId":"$IDENTITY_SD_JWT_PROFILE_ID"$overrides}]"""
                        } else {
                            """"profileId":"$OPEN_BADGE_PROFILE_ID"$overrides"""
                        }
                        val modeField = mode?.let { ",\"issuerStateMode\":$it" }.orEmpty()
                        val body = """{$selection,"authMethod":"AUTHORIZED","valueMode":"$valueMode"$modeField}"""
                        val response = client.post("/issuer2/credential-offers") {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        val includesState = mode == "\"INCLUDE\""
                        if (withOverrides && !includesState) {
                            assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
                            assertTrue(response.bodyAsText().contains("runtimeOverrides require issuerStateMode INCLUDE"), response.bodyAsText())
                        } else {
                            assertEquals(HttpStatusCode.Created, response.status, "$body: ${response.bodyAsText()}")
                            val receipt = json.parseToJsonElement(response.bodyAsText()).jsonObject
                            assertEquals(if (includesState) "INCLUDE" else "OMIT", receipt["issuerStateMode"]?.jsonPrimitive?.content, body)
                            val offerRequest = CredentialOfferParser.parseCredentialOfferUrl(receipt.getValue("credentialOffer").jsonPrimitive.content)
                            val offer = when (valueMode) {
                                CredentialOfferValueMode.BY_REFERENCE -> {
                                    assertNull(offerRequest.credentialOffer)
                                    val offerUri = Url(assertNotNull(offerRequest.credentialOfferUri))
                                    val fetched = client.get("${offerUri.encodedPath}?${offerUri.encodedQuery}")
                                    assertEquals(HttpStatusCode.OK, fetched.status, fetched.bodyAsText())
                                    json.parseToJsonElement(fetched.bodyAsText()).jsonObject
                                }
                                CredentialOfferValueMode.BY_VALUE -> {
                                    assertNull(offerRequest.credentialOfferUri)
                                    assertNotNull(offerRequest.credentialOffer)
                                    val offerUrl = Url(receipt.getValue("credentialOffer").jsonPrimitive.content)
                                    json.parseToJsonElement(assertNotNull(offerUrl.parameters["credential_offer"])).jsonObject
                                }
                            }
                            val grant = offer.getValue("grants").jsonObject.getValue("authorization_code").jsonObject
                            assertEquals(if (batch) 2 else 1, offer.getValue("credential_configuration_ids").jsonArray.size, body)
                            if (includesState) {
                                assertEquals(receipt.getValue("offerId"), grant["issuer_state"], body)
                            } else {
                                assertFalse("issuer_state" in grant, body)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun bundledPortraitProfilesProduceTaggedCaptureTimestamps() {
        val serviceConfig = issuer2ConfigDir()
        val dockerConfig = serviceConfig.parent.parent.parent.resolve("docker-compose/issuer-api2/config/issuer2-profiles.conf")
        for ((profileFile, expectedCount) in listOf(serviceConfig.resolve("issuer2-profiles.conf") to 2, dockerConfig to 2)) {
            loadIssuer2ConfigFiles(profileFile)
            var checked = 0
            for ((profileId, profile) in ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles) {
                for ((namespace, mapping) in profile.mDocNameSpacesDataMappingConfig.orEmpty()) {
                    val captureMapping = mapping.entriesConfigMap["portrait_capture_date"] ?: continue
                    val value = assertNotNull(profile.credentialData[namespace]?.jsonObject?.get("portrait_capture_date"), profileId)
                    assertStringConversion(mapping.entriesConfigMap, "portrait_capture_date", StringToCborTypeConversion.STRING_TO_T_DATE)
                    val timestamp = value.jsonPrimitive.content
                    assertEquals(20, timestamp.length, profileId)
                    assertEquals(timestamp, Instant.parse(timestamp).toString(), profileId)
                    assertContentEquals(
                        byteArrayOf(0xc0.toByte(), 0x74) + timestamp.encodeToByteArray(),
                        coseCompliantCbor.encodeToByteArray(captureMapping.executeMapping(value)),
                        "$profileId / $namespace",
                    )
                    checked++
                }
            }
            assertEquals(expectedCount, checked, profileFile.toString())
        }
    }

    @Test
    fun shouldCreateCredentialOffersFromConfiguredProfiles() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()

        // Start at the management API boundary: profiles are config-backed and should be
        // discoverable before an operator can create offers from them.
        val profiles = client.listProfiles()
        assertFalse(profiles.isEmpty(), "Expected issuer2 config to expose credential profiles")

        val representativeProfiles = listOf(
            client.getProfile(OPEN_BADGE_PROFILE_ID),
            client.getProfile(ISO_MDL_PROFILE_ID),
            client.getProfile(ISO_PHOTO_ID_PROFILE_ID),
            client.getProfile(IDENTITY_SD_JWT_PROFILE_ID),
            client.getProfile(EHIC_SD_JWT_PROFILE_ID),
        )

        representativeProfiles.forEach { profile ->
            assertConfiguredProfileCanCreateOffer(client, profile)
        }
    }

    @Test
    fun shouldCreateConfiguredCredentialOffersForSupportedModes() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val profile = client.getProfile(IDENTITY_SD_JWT_PROFILE_ID)

        // These are the modes exposed to issuer clients. They should work from real
        // config, not only from a synthetic in-test profile.
        assertConfiguredOfferMode(
            client = client,
            profile = profile,
            authMethod = AuthenticationMethod.PRE_AUTHORIZED,
            valueMode = CredentialOfferValueMode.BY_REFERENCE,
        )
        assertConfiguredOfferMode(
            client = client,
            profile = profile,
            authMethod = AuthenticationMethod.PRE_AUTHORIZED,
            valueMode = CredentialOfferValueMode.BY_VALUE,
        )
        assertConfiguredOfferMode(
            client = client,
            profile = profile,
            authMethod = AuthenticationMethod.AUTHORIZED,
            valueMode = CredentialOfferValueMode.BY_REFERENCE,
        )
        assertConfiguredOfferMode(
            client = client,
            profile = profile,
            authMethod = AuthenticationMethod.AUTHORIZED,
            valueMode = CredentialOfferValueMode.BY_VALUE,
        )

        val authorizedWithIssuerState = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                valueMode = CredentialOfferValueMode.BY_VALUE,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )
        assertEquals(authorizedWithIssuerState.offerId, authorizedWithIssuerState.inlineOffer().grants?.authorizationCode?.issuerState)

        val providedTxCode = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                txCode = TX_CODE,
                txCodeValue = TX_CODE_VALUE,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )
        assertEquals(TX_CODE_VALUE, providedTxCode.txCodeValue)
        assertEquals(TX_CODE, providedTxCode.resolveOffer(client).grants?.preAuthorizedCode?.txCode)

        val generatedTxCode = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                txCode = TX_CODE,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )
        assertEquals(TX_CODE.length, assertNotNull(generatedTxCode.txCodeValue).length)

        assertConfiguredCustomExpiry(client, profile)
        assertConfiguredNoExpiry(client, profile)
    }

    @Test
    fun shouldStoreConfiguredCredentialOfferSessions() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val profile = client.getProfile(ISO_PHOTO_ID_PROFILE_ID)

        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )

        // The session is the immutable issuance input snapshot. Credential issuance will
        // read from this later instead of re-reading mutable profile config.
        val session = client.getSession(response.offerId)
        assertEquals(response.offerId, session.sessionId)
        val issuanceRequest = session.issuanceRequests.single()
        assertEquals(profile.profileId, issuanceRequest.profileId)
        assertEquals(profile.credentialConfigurationId, issuanceRequest.credentialConfigurationId)
        assertEquals(AuthenticationMethod.PRE_AUTHORIZED, session.authenticationMethod)
        assertEquals(IssuanceSessionStatus.ACTIVE, session.status)
        assertEquals(response.expiresAt, session.expiresAt.toEpochMilliseconds())
        assertEquals(response.resolveOffer(client), session.credentialOffer)
    }

    @Test
    fun shouldCreateUrlSafeInvitationsWith256RandomBits() = testApplication {
        withInvitationModule { module, sessions ->
            val invitation = module.credentialOfferService.createPreAuthorizedInvitation(
                profileId = OPEN_BADGE_PROFILE_ID,
                overrides = CredentialOfferRuntimeOverrides(),
                sessionId = null,
                validitySeconds = 3600,
                invitationEndpoint = "http://localhost/invitations",
            )
            val uri = Url(assertNotNull(CredentialOfferParser.parseCredentialOfferUrl(invitation.credentialOffer).credentialOfferUri))
            val secret = assertNotNull(uri.parameters["invitation"])
            assertEquals(32, Base64.getUrlDecoder().decode(secret).size)
            assertTrue(secret.matches(Regex("[A-Za-z0-9_-]{43}")))
            val session = assertNotNull(sessions.get(invitation.offerId))
            assertEquals(secret, session.preAuthorizedInvitationId)
            assertEquals(invitation, module.credentialOfferService.preAuthorizedInvitation(session, "http://localhost/invitations"))
            assertNotNull(module.credentialOfferService.resolvePreAuthorizedInvitation(invitation.offerId, secret, 300))
        }
    }

    @Test
    fun shouldResolvePersistedLegacyUuidInvitations() = testApplication {
        withInvitationModule { module, sessions ->
            val invitation = module.credentialOfferService.createPreAuthorizedInvitation(
                profileId = OPEN_BADGE_PROFILE_ID,
                overrides = CredentialOfferRuntimeOverrides(),
                sessionId = null,
                validitySeconds = 3600,
                invitationEndpoint = "http://localhost/invitations",
            )
            val legacySecret = "b1dc12e8-4bc8-4b4a-b6a0-9ba182592bd6"
            sessions.save(assertNotNull(sessions.get(invitation.offerId)).copy(preAuthorizedInvitationId = legacySecret))
            val restored = assertNotNull(sessions.get(invitation.offerId))
            val restoredInvitation = assertNotNull(module.credentialOfferService.preAuthorizedInvitation(restored, "http://localhost/invitations"))
            val uri = Url(assertNotNull(CredentialOfferParser.parseCredentialOfferUrl(restoredInvitation.credentialOffer).credentialOfferUri))
            assertEquals(legacySecret, uri.parameters["invitation"])
            val offer = assertNotNull(module.credentialOfferService.resolvePreAuthorizedInvitation(invitation.offerId, legacySecret, 300))
            assertEquals(offer, module.credentialOfferService.resolvePreAuthorizedInvitation(invitation.offerId, legacySecret, 300))
        }
    }

    @Test
    fun shouldApplyRuntimeOverridesToConfiguredCredentialOfferSessions() = testApplication {
        val sessions = ConfiguredIssuanceSessionRepository()
        installIssuer2WithConfigFiles {
            configurePlugins()
            val module = Issuer2Module(
                serviceConfig = ConfigManager.getConfig(),
                metadataConfig = ConfigManager.getConfig(),
                profilesConfig = ConfigManager.getConfig(),
                issuanceSessionRepository = sessions,
            )
            monitor.subscribe(ApplicationStopped) { module.close() }
            routing {
                module.managementController.register(this)
                module.openId4VciController.register(this)
            }
        }
        val client = apiClient()
        val profile = client.getProfile(IDENTITY_SD_JWT_PROFILE_ID)
        val configuredKey = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(profile.profileId).issuerKey
        val selectiveDisclosure = SDMap.generateSDMap(listOf("given_name", "family_name"))
        val issuerKeyOverride = buildJsonObject {
            put("type", "jwk")
            put("jwk", JWKKey.generate(KeyType.secp256r1).exportJWKObject())
        }

        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                runtimeOverrides = CredentialOfferRuntimeOverrides(
                    issuerDid = "did:example:issuer-override",
                    issuerKey = issuerKeyOverride,
                    credentialData = buildJsonObject {
                        put("given_name", "Jane")
                        put("family_name", "Doe")
                        put("birthdate", "2000-01-01")
                    },
                    mapping = buildJsonObject {
                        put("iat", "<timestamp>")
                    },
                    selectiveDisclosure = selectiveDisclosure,
                    idTokenClaimsMapping = mapOf(
                        "$.given_name" to "$.given_name",
                        "$.family_name" to "$.family_name",
                    ),
                    x5Chain = listOf("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"),
                    notifications = IssuanceNotifications(
                        webhook = IssuanceNotifications.WebhookNotification(
                            url = "https://issuer.example/webhooks/issuer2",
                        ),
                    ),
                ),
            )
        )

        val session = client.getSession(response.offerId)
        val issuanceRequest = session.issuanceRequests.single()
        val redactedKey = buildJsonObject { put("type", "redacted") }
        assertTrue(issuanceRequest.issuerKey == redactedKey, "Session detail should mask the override key")
        val listedRequest = client.listSessions().single { it.sessionId == response.offerId }.issuanceRequests.single()
        assertTrue(listedRequest.issuerKey == redactedKey, "Session list should mask the override key")
        assertEquals("did:example:issuer-override", issuanceRequest.issuerDid)
        assertEquals("Jane", issuanceRequest.credentialData["given_name"]?.jsonPrimitive?.content)
        assertEquals("<timestamp>", issuanceRequest.mapping?.get("iat")?.jsonPrimitive?.content)
        val sessionSelectiveDisclosure = assertNotNull(issuanceRequest.selectiveDisclosure)
        assertNotNull(sessionSelectiveDisclosure["given_name"])
        assertNotNull(sessionSelectiveDisclosure["family_name"])
        assertEquals("$.given_name", issuanceRequest.idTokenClaimsMapping?.get("$.given_name"))
        assertEquals(listOf("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"), issuanceRequest.x5Chain)
        assertEquals("https://issuer.example/webhooks/issuer2", session.notifications?.webhook?.url)

        val unchangedProfile = client.getProfile(profile.profileId)
        assertEquals(profile.issuerDid, unchangedProfile.issuerDid)
        assertTrue(unchangedProfile.issuerKey == redactedKey, "Profile should mask the configured key")
        assertEquals(profile.credentialData, unchangedProfile.credentialData)

        val storedOverride = assertNotNull(sessions.get(response.offerId)).issuanceRequests.single()
        assertTrue(storedOverride.issuerKey == issuerKeyOverride, "The first offer should store its override key")

        val defaultOffer = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
            )
        )
        val storedDefault = assertNotNull(sessions.get(defaultOffer.offerId)).issuanceRequests.single()
        assertTrue(storedDefault.issuerKey == configuredKey, "A subsequent offer should store the configured key")

        val overrideKeyId = KeyManager.resolveSerializedKey(issuerKeyOverride).getKeyId()
        val jwks = client.get("/openid4vci/jwks").body<JsonObject>()
        val exposedKids = assertNotNull(jwks["keys"]?.jsonArray)
            .mapNotNull { key -> key.jsonObject["kid"]?.jsonPrimitive?.contentOrNull }
            .toSet()
        assertTrue(overrideKeyId in exposedKids, "Expected runtime issuerKey to be exposed through JWKS")
    }

    @Test
    fun shouldApplyAuthorizedTransactionDataTypesRuntimeOverrideToOfferSession() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val profile = client.getProfile(EU_AGE_VERIFICATION_PROFILE_ID)
        assertNull(
            profile.authorizedTransactionDataTypes,
            "euAgeVerificationMdoc must not authorize transaction data at the profile, so the offer override is the grant",
        )

        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                runtimeOverrides = CredentialOfferRuntimeOverrides(
                    authorizedTransactionDataTypes = listOf(SCA_PAYMENT_TRANSACTION_DATA_TYPE),
                ),
            )
        )

        val session = client.getSession(response.offerId)
        assertEquals(
            listOf(SCA_PAYMENT_TRANSACTION_DATA_TYPE),
            session.issuanceRequests.single().authorizedTransactionDataTypes,
        )
        assertNull(client.getProfile(profile.profileId).authorizedTransactionDataTypes)
    }

    @Test
    fun shouldMergeCredentialDataRuntimeOverridesWithConfiguredProfileData() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val profile = client.getProfile(IDENTITY_SD_JWT_PROFILE_ID)

        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                runtimeOverrides = CredentialOfferRuntimeOverrides(
                    credentialData = buildJsonObject {
                        put("given_name", "Alice")
                        putJsonObject("address") {
                            put("locality", "Override City")
                        }
                    },
                ),
            )
        )

        // credentialData runtime overrides patch the configured profile data. This lets an
        // issuer change one claim for a session without sending a full credential payload.
        val session = client.getSession(response.offerId)
        val issuanceRequest = session.issuanceRequests.single()
        assertEquals("Alice", issuanceRequest.credentialData["given_name"]?.jsonPrimitive?.content)
        assertEquals(profile.credentialData["family_name"], issuanceRequest.credentialData["family_name"])
        assertEquals(profile.credentialData["email"], issuanceRequest.credentialData["email"])

        val configuredAddress = assertNotNull(profile.credentialData["address"]?.jsonObject)
        val sessionAddress = assertNotNull(issuanceRequest.credentialData["address"]?.jsonObject)
        assertEquals("Override City", sessionAddress["locality"]?.jsonPrimitive?.content)
        assertEquals(configuredAddress["street_address"], sessionAddress["street_address"])
        assertEquals(configuredAddress["region"], sessionAddress["region"])
        assertEquals(configuredAddress["country"], sessionAddress["country"])
    }

    @Test
    fun shouldCreateDocumentedMdocPhotoIdOfferWithMappedCredentialDataOverrides() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()

        val response = client.createCredentialOffer(
            Issuer2RequestExamples.PRE_AUTHORIZED_MDOC_PHOTO_ID_OFFER_WITH_CREDENTIAL_DATA_OVERRIDE
        )

        // Keep the Swagger example aligned with the configured mDOC namespaces. Date
        // overrides belong to the common ISO 23220 namespace, where the full-date mapping
        // is configured before the credential is encoded as CBOR.
        val session = client.getSession(response.offerId)
        val commonNamespace = assertNotNull(
            session.issuanceRequests.single().credentialData[ISO_PHOTO_ID_COMMON_NAMESPACE_ID]?.jsonObject,
            "Expected Photo ID common namespace override data",
        )
        val photoIdNamespace = assertNotNull(
            session.issuanceRequests.single().credentialData[ISO_PHOTO_ID_CONFIGURATION_ID]?.jsonObject,
            "Expected Photo ID extension namespace override data",
        )

        assertEquals("Jane", commonNamespace["given_name"]?.jsonPrimitive?.content)
        assertEquals("Doe", commonNamespace["family_name"]?.jsonPrimitive?.content)
        assertEquals("2003-12-21", commonNamespace["birth_date"]?.jsonPrimitive?.content)
        assertEquals("2025-12-13", commonNamespace["issue_date"]?.jsonPrimitive?.content)
        assertEquals("2026-12-13", commonNamespace["expiry_date"]?.jsonPrimitive?.content)
        assertNull(
            photoIdNamespace["birth_date"],
            "Date fields must not be placed in the Photo ID extension namespace",
        )
        assertEquals("123456", photoIdNamespace["person_id"]?.jsonPrimitive?.content)
        assertEquals("654321", photoIdNamespace["administrative_number"]?.jsonPrimitive?.content)

        val commonNamespaceMapping = assertNotNull(
            session.issuanceRequests.single().mDocNameSpacesDataMappingConfig
                ?.get(ISO_PHOTO_ID_COMMON_NAMESPACE_ID)
                ?.entriesConfigMap,
            "Expected Photo ID common namespace mDOC mapping",
        )
        assertStringConversion(commonNamespaceMapping, "birth_date", StringToCborTypeConversion.STRING_TO_FULL_DATE)
        assertStringConversion(commonNamespaceMapping, "issue_date", StringToCborTypeConversion.STRING_TO_FULL_DATE)
        assertStringConversion(commonNamespaceMapping, "expiry_date", StringToCborTypeConversion.STRING_TO_FULL_DATE)
    }

    @Test
    fun shouldRejectRuntimeOverridesForAuthorizedOffersWithoutIssuerState() {
        val error = assertFailsWith<IllegalArgumentException> {
            CredentialOfferCreateRequest(
                profileId = OPEN_BADGE_PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.OMIT,
                runtimeOverrides = CredentialOfferRuntimeOverrides(
                    credentialData = buildJsonObject {
                        putJsonObject("credentialSubject") {
                            putJsonObject("achievement") {
                                put("name", "Computer Science")
                            }
                        }
                    },
                ),
            )
        }

        assertEquals(
            "runtimeOverrides require issuerStateMode INCLUDE for AUTHORIZED credential offers",
            error.message,
        )
    }

    @Test
    fun shouldRejectMsoDataRuntimeOverrideOnNonMdocProfile() = testApplication {
        installIssuer2()

        val response = apiClient().post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(
                CredentialOfferCreateRequest(
                    profileId = OPEN_BADGE_PROFILE_ID,
                    authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                    runtimeOverrides = CredentialOfferRuntimeOverrides(
                        msoData = MsoData(validUntil = "<timestamp-in:30d>"),
                    ),
                ),
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("msoData is only supported for mso_mdoc credential profiles"))
    }

    @Test
    fun shouldRejectBlankMsoDataRuntimeOverride() = testApplication {
        installIssuer2WithConfigFiles()

        val response = apiClient().post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"profileId":"$ISO_MDL_PROFILE_ID","authMethod":"PRE_AUTHORIZED","runtimeOverrides":{"msoData":{"validUntil":""}}}"""
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("validUntil"), response.bodyAsText())
    }

    @Test
    fun shouldRejectWhitespaceMsoDataRuntimeOverride() = testApplication {
        installIssuer2WithConfigFiles()

        val response = apiClient().post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"profileId":"$ISO_MDL_PROFILE_ID","authMethod":"PRE_AUTHORIZED","runtimeOverrides":{"msoData":{"validFrom":"  "}}}"""
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("validFrom"), response.bodyAsText())
    }

    @Test
    fun shouldCreateCredentialOffersForDocumentedModes() = testApplication {
        installIssuer2()
        val client = apiClient()

        assertAuthorizedByReferenceOffer(client)
        assertAuthorizedByValueOffer(client)
        assertAuthorizedByValueOfferWithIssuerState(client)
        assertPreAuthorizedByReferenceOfferWithProvidedTxCode(client)
        assertPreAuthorizedByReferenceOfferWithGeneratedTxCode(client)
        assertPreAuthorizedByValueOffer(client)
        assertCustomExpiry(client)
        assertNoExpiry(client)
        assertRuntimeOverrides(client)
    }

    @Test
    fun shouldReturnNotFoundForUnknownCredentialOffer() = testApplication {
        installIssuer2()

        val response = apiClient().get("/openid4vci/credential-offer?id=unknown-offer")

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun shouldTreatReportedLookupInputsAsExactIdentifiers() = testApplication {
        installIssuer2WithConfigFiles {
            configureStatusPages()
            issuer2Module(withPlugins = true)
        }
        val client = apiClient()
        for (path in listOf(
            "/issuer2/profiles/%3Cexample%3E",
            "/issuer2/sessions/%3Cexample%3E",
            "/openid4vci/credential-offer?id=%3Cexample%3E",
        )) {
            val response = client.get(path)
            assertEquals(HttpStatusCode.NotFound, response.status, "$path: ${response.bodyAsText()}")
            assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
            assertTrue(Json.parseToJsonElement(response.bodyAsText()) is JsonObject)
        }
        assertEquals(HttpStatusCode.BadRequest, client.get("/openid4vci/credential-offer").status)
        assertEquals(HttpStatusCode.OK, client.get("/issuer2/profiles/$OPEN_BADGE_PROFILE_ID").status)
        assertEquals(emptyList(), client.listSessions())
    }

    private suspend fun assertAuthorizedByReferenceOffer(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
            )
        )

        assertEquals(AuthenticationMethod.AUTHORIZED, response.authMethod)
        assertEquals(IssuerStateMode.OMIT, response.issuerStateMode)
        val offerRequest = CredentialOfferParser.parseCredentialOfferUrl(response.credentialOffer)
        assertNull(offerRequest.credentialOffer)
        val credentialOfferUri = assertNotNull(offerRequest.credentialOfferUri)
        assertTrue(
            credentialOfferUri.endsWith("/openid4vci/credential-offer?id=${response.offerId}"),
            "Expected by-reference offer URI to point to the OSS issuer2 credential-offer endpoint",
        )
        assertNull(response.resolveOffer(client).grants?.authorizationCode?.issuerState)
    }

    private suspend fun assertAuthorizedByValueOffer(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_VALUE,
            )
        )

        val offer = response.inlineOffer()
        assertEquals(ISSUER_BASE_URL, offer.credentialIssuer)
        assertEquals(listOf(CREDENTIAL_CONFIGURATION_ID), offer.credentialConfigurationIds)
        assertEquals(IssuerStateMode.OMIT, response.issuerStateMode)
        assertNull(offer.grants?.authorizationCode?.issuerState)
    }

    private suspend fun assertAuthorizedByValueOfferWithIssuerState(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                valueMode = CredentialOfferValueMode.BY_VALUE,
            )
        )

        assertEquals(IssuerStateMode.INCLUDE, response.issuerStateMode)
        assertEquals(response.offerId, response.inlineOffer().grants?.authorizationCode?.issuerState)
    }

    private suspend fun assertPreAuthorizedByReferenceOfferWithProvidedTxCode(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                txCode = TX_CODE,
                txCodeValue = TX_CODE_VALUE,
            )
        )

        assertEquals(AuthenticationMethod.PRE_AUTHORIZED, response.authMethod)
        assertNull(response.issuerStateMode)
        assertEquals(TX_CODE_VALUE, response.txCodeValue)
        assertEquals(TX_CODE, response.resolveOffer(client).grants?.preAuthorizedCode?.txCode)
    }

    private suspend fun assertPreAuthorizedByReferenceOfferWithGeneratedTxCode(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                txCode = TX_CODE,
            )
        )

        val txCodeValue = assertNotNull(response.txCodeValue)
        assertEquals(6, txCodeValue.length)
        assertEquals(TX_CODE, response.resolveOffer(client).grants?.preAuthorizedCode?.txCode)
    }

    private suspend fun assertPreAuthorizedByValueOffer(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_VALUE,
            )
        )

        val offer = response.inlineOffer()
        assertNotNull(offer.grants?.preAuthorizedCode?.preAuthorizedCode)
        assertNull(offer.grants?.authorizationCode)
    }

    private suspend fun assertCustomExpiry(client: HttpClient) {
        val expectedNotBefore = Clock.System.now().plus(TWO_MINUTES_SECONDS.seconds).toEpochMilliseconds()
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                expiresInSeconds = TWO_MINUTES_SECONDS,
            )
        )
        val expectedNotAfter = Clock.System.now().plus(TWO_MINUTES_SECONDS.seconds).toEpochMilliseconds()

        assertTrue(
            response.expiresAt in expectedNotBefore..expectedNotAfter,
            "Expected expiresAt to respect expiresInSeconds=$TWO_MINUTES_SECONDS",
        )
    }

    private suspend fun assertNoExpiry(client: HttpClient) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                expiresInSeconds = -1L,
            )
        )

        assertEquals(Instant.DISTANT_FUTURE.toEpochMilliseconds(), response.expiresAt)
        val session = client.getSession(response.offerId)
        assertEquals(Instant.DISTANT_FUTURE, session.expiresAt)
    }

    private suspend fun assertRuntimeOverrides(client: HttpClient) {
        val selectiveDisclosure = SDMap.generateSDMap(listOf("credentialSubject.givenName"))
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = PROFILE_ID,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                runtimeOverrides = CredentialOfferRuntimeOverrides(
                    credentialData = buildJsonObject {
                        putJsonObject("credentialSubject") {
                            put("givenName", "Jane")
                            put("familyName", "Doe")
                        }
                    },
                    selectiveDisclosure = selectiveDisclosure,
                    notifications = IssuanceNotifications(
                        webhook = IssuanceNotifications.WebhookNotification(
                            url = "https://issuer.example/webhooks/issuance",
                        ),
                    ),
                ),
            )
        )

        val session = client.getSession(response.offerId)
        val issuanceRequest = session.issuanceRequests.single()
        assertEquals("Jane", issuanceRequest.credentialData["credentialSubject"]?.jsonObject?.get("givenName")?.jsonPrimitive?.content)
        assertEquals("did:example:holder", issuanceRequest.credentialData["credentialSubject"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
        assertEquals("https://issuer.example/webhooks/issuance", session.notifications?.webhook?.url)
        assertNotNull(issuanceRequest.selectiveDisclosure?.get("credentialSubject"))
    }

    private suspend fun assertConfiguredProfileCanCreateOffer(
        client: HttpClient,
        profile: CredentialProfile,
    ) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                valueMode = CredentialOfferValueMode.BY_REFERENCE,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )

        val offer = response.resolveOffer(client)
        assertEquals(configuredIssuerBaseUrl(), offer.credentialIssuer)
        assertEquals(listOf(profile.credentialConfigurationId), offer.credentialConfigurationIds)
        assertNotNull(offer.grants?.preAuthorizedCode?.preAuthorizedCode)

        val session = client.getSession(response.offerId)
        assertEquals(profile.profileId, session.issuanceRequests.single().profileId)
        assertEquals(profile.credentialConfigurationId, session.issuanceRequests.single().credentialConfigurationId)
    }

    private suspend fun assertConfiguredOfferMode(
        client: HttpClient,
        profile: CredentialProfile,
        authMethod: AuthenticationMethod,
        valueMode: CredentialOfferValueMode,
    ) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = authMethod,
                valueMode = valueMode,
                runtimeOverrides = when (authMethod) {
                    AuthenticationMethod.PRE_AUTHORIZED -> runtimeOverridesForConfiguredProfile(profile.profileId)
                    AuthenticationMethod.AUTHORIZED -> null
                },
            )
        )

        val offer = when (valueMode) {
            CredentialOfferValueMode.BY_VALUE -> response.inlineOffer()
            CredentialOfferValueMode.BY_REFERENCE -> response.resolveOffer(client)
        }
        assertEquals(configuredIssuerBaseUrl(), offer.credentialIssuer)
        assertEquals(listOf(profile.credentialConfigurationId), offer.credentialConfigurationIds)
        when (authMethod) {
            AuthenticationMethod.PRE_AUTHORIZED -> {
                assertNull(response.issuerStateMode)
                assertNotNull(offer.grants?.preAuthorizedCode?.preAuthorizedCode)
                assertNull(offer.grants?.authorizationCode)
            }
            AuthenticationMethod.AUTHORIZED -> {
                assertEquals(IssuerStateMode.OMIT, response.issuerStateMode)
                assertNotNull(offer.grants?.authorizationCode)
                assertNull(offer.grants?.authorizationCode?.issuerState)
                assertNull(offer.grants?.preAuthorizedCode)
            }
        }
    }

    private suspend fun assertConfiguredCustomExpiry(
        client: HttpClient,
        profile: CredentialProfile,
    ) {
        val expectedNotBefore = Clock.System.now().plus(TWO_MINUTES_SECONDS.seconds).toEpochMilliseconds()
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                expiresInSeconds = TWO_MINUTES_SECONDS,
            )
        )
        val expectedNotAfter = Clock.System.now().plus(TWO_MINUTES_SECONDS.seconds).toEpochMilliseconds()

        assertTrue(response.expiresAt in expectedNotBefore..expectedNotAfter)
        assertEquals(response.expiresAt, client.getSession(response.offerId).expiresAt.toEpochMilliseconds())
    }

    private suspend fun assertConfiguredNoExpiry(
        client: HttpClient,
        profile: CredentialProfile,
    ) {
        val response = client.createCredentialOffer(
            CredentialOfferCreateRequest(
                profileId = profile.profileId,
                authMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
                expiresInSeconds = -1L,
                runtimeOverrides = runtimeOverridesForConfiguredProfile(profile.profileId),
            )
        )

        assertEquals(Instant.DISTANT_FUTURE.toEpochMilliseconds(), response.expiresAt)
        assertEquals(Instant.DISTANT_FUTURE, client.getSession(response.offerId).expiresAt)
    }

    private suspend fun HttpClient.listProfiles(): List<CredentialProfile> =
        get("/issuer2/profiles").also {
            assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
        }.body()

    private suspend fun HttpClient.getProfile(profileId: String): CredentialProfile =
        get("/issuer2/profiles/$profileId").also {
            assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
        }.body()

    private suspend fun HttpClient.createCredentialOffer(
        request: CredentialOfferCreateRequest,
    ): CredentialOfferCreateResponse {
        val response = post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private fun CredentialOfferCreateResponse.inlineOffer(): CredentialOffer {
        val offerRequest = CredentialOfferParser.parseCredentialOfferUrl(credentialOffer)
        assertNull(offerRequest.credentialOfferUri)
        return assertNotNull(offerRequest.credentialOffer)
    }

    private suspend fun CredentialOfferCreateResponse.resolveOffer(client: HttpClient): CredentialOffer {
        val offerRequest = CredentialOfferParser.parseCredentialOfferUrl(credentialOffer)
        offerRequest.credentialOffer?.let { return it }

        val credentialOfferUri = assertNotNull(offerRequest.credentialOfferUri)
        val url = Url(credentialOfferUri)
        val query = url.encodedQuery.takeIf { it.isNotBlank() }?.let { "?$it" } ?: ""
        return client.get("${url.encodedPath}$query").also {
            assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
        }.body()
    }

    @Test
    fun shouldNotLogRedeemableOfferData() {
        // A webhook makes the shared delivery worker log each outcome; those lines must not carry the session ID.
        val notificationServer = Issuer2TestNotificationServer().apply { startServer() }
        try {
            testApplication {
                installIssuer2WithConfigFiles()
                val client = apiClient()
                client.listProfiles()

                val captured = java.util.concurrent.ConcurrentLinkedQueue<String>()
                loggingConfiguration(append = true) {
                    sink("test-log-capture", RENDER_SIMPLE, SendString { captured += it })
                    // INFO is what production emits; lower levels are a separate decision (session ids in debug lines).
                    logging { fromMinLevel(Level.INFO) { toSink("test-log-capture") } }
                }
                try {
                    // BY_VALUE delivers successfully; BY_REFERENCE gets 503s, so it is retried once and then dead-lettered.
                    val webhookUrls = mapOf(
                        CredentialOfferValueMode.BY_VALUE to notificationServer.webhookUrl(),
                        CredentialOfferValueMode.BY_REFERENCE to notificationServer.unavailableWebhookUrl(),
                    )
                    val secrets = mutableListOf<String>()
                    for (valueMode in CredentialOfferValueMode.entries) {
                        val response = client.createCredentialOffer(
                            CredentialOfferCreateRequest(
                                profileId = OPEN_BADGE_PROFILE_ID,
                                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                                valueMode = valueMode,
                                txCode = TX_CODE,
                                txCodeValue = TX_CODE_VALUE,
                                runtimeOverrides = CredentialOfferRuntimeOverrides(
                                    notifications = IssuanceNotifications(
                                        webhook = IssuanceNotifications.WebhookNotification(
                                            url = assertNotNull(webhookUrls[valueMode]),
                                            retryPolicy = WebhookRetryPolicy(
                                                maxAttempts = 2,
                                                initialBackoffSeconds = 0,
                                                maxBackoffSeconds = 0,
                                            ),
                                        ),
                                    ),
                                ),
                            )
                        )
                        // Redeeming by reference is what a wallet does, and its request must not log the reference either.
                        val preAuthorizedCode = response.resolveOffer(client).grants?.preAuthorizedCode?.preAuthorizedCode
                        secrets += listOf(response.credentialOffer, response.offerId, assertNotNull(preAuthorizedCode))
                    }

                    // Access logs and webhook worker outcomes are asynchronous: wait for each before inspecting the output.
                    fun count(fragment: String) = captured.count { fragment in it }
                    val expected = mapOf(
                        "Created: POST /issuer2/credential-offers" to 2,
                        "OK: GET /openid4vci/credential-offer in " to 1,
                        "Webhook delivered (deliveryId=" to 1,
                        "Webhook delivery failed and will be retried (deliveryId=" to 1,
                        "Webhook moved to dead-letter (deliveryId=" to 1,
                    )
                    val deadline = Clock.System.now() + 10.seconds
                    while (expected.any { (fragment, min) -> count(fragment) < min } && Clock.System.now() < deadline) {
                        kotlinx.coroutines.delay(50)
                    }
                    for ((fragment, min) in expected) {
                        assertTrue(count(fragment) >= min, "Expected at least $min log line(s) containing '$fragment'")
                    }

                    val logs = captured.joinToString("\n")
                    for (secret in secrets + TX_CODE_VALUE) {
                        val leaked = secret in logs
                        assertFalse(leaked, "Redeemable offer data appeared in production logs")
                    }
                    // Webhook event names such as credential_offer_created are safe; the offer parameters and payload are not.
                    val payloadMarkers = listOf(
                        "openid-credential-offer",
                        "credential_offer=",
                        "credential_offer_uri=",
                        "\"credential_offer",
                        "pre-authorized_code",
                        "target=",
                    )
                    for (marker in payloadMarkers) {
                        val leaked = marker in logs
                        assertFalse(leaked, "Offer payload or session reference appeared in production logs")
                    }
                } finally {
                    loggingConfiguration { ANSI_INFO(this) }
                }
            }
        } finally {
            notificationServer.stopServer()
        }
    }

    private suspend fun ApplicationTestBuilder.withInvitationModule(
        test: suspend (Issuer2Module, ConfiguredIssuanceSessionRepository) -> Unit,
    ) {
        val sessions = ConfiguredIssuanceSessionRepository()
        lateinit var module: Issuer2Module
        installIssuer2WithConfigFiles {
            module = Issuer2Module(
                serviceConfig = ConfigManager.getConfig(),
                metadataConfig = ConfigManager.getConfig(),
                profilesConfig = ConfigManager.getConfig(),
                issuanceSessionRepository = sessions,
            )
            monitor.subscribe(ApplicationStopped) { module.close() }
        }
        startApplication()
        test(module, sessions)
    }

    private fun ApplicationTestBuilder.installIssuer2WithConfigFiles(
        startIssuer: Application.() -> Unit = { issuer2Module(withPlugins = true) },
    ) {
        loadIssuer2ConfigFiles()
        application {
            install(ServerContentNegotiation) {
                json(json)
            }
            issuer2AuthenticationPluginAmendment()
            AuthenticationServiceModule.run { enable() }
            startIssuer()
        }
    }

    private fun ApplicationTestBuilder.installIssuer2() {
        configureIssuer2Configs()
        application {
            install(ServerContentNegotiation) {
                json(json)
            }
            configureStatusPages()
            issuer2AuthenticationPluginAmendment()
            AuthenticationServiceModule.run { enable() }
            issuer2Module(withPlugins = true)
        }
    }

    private fun ApplicationTestBuilder.apiClient() = createClient {
        followRedirects = false
        install(ClientContentNegotiation) {
            json(json)
        }
    }

    private fun loadIssuer2ConfigFiles(profilesFile: Path? = null) {
        ConfigManager.preclear()
        FeatureManager.preclear()
        registerIssuer2ConfigDecoders()
        configFiles.forEach { (id, _) -> System.clearProperty("config.file.$id") }

        val configDir = issuer2ConfigDir()
        configFiles.forEach { (id, type) ->
            val file = if (id == "issuer2-profiles" && profilesFile != null) profilesFile else configDir.resolve("$id.conf")
            System.setProperty("config.file.$id", file.toString())
            ConfigManager.registerConfig(id, type)
        }
        ConfigManager.loadConfigs()
    }

    private fun issuer2ConfigDir(): Path =
        listOf(
            Path.of("config"),
            Path.of("waltid-services/waltid-issuer-api2/config"),
            Path.of("waltid-identity/waltid-services/waltid-issuer-api2/config"),
        )
            .map { it.toAbsolutePath().normalize() }
            .firstOrNull { Files.isRegularFile(it.resolve("issuer-service.conf")) }
            ?: error("Could not locate waltid-issuer-api2 config directory")

    private fun configureIssuer2Configs() {
        ConfigManager.preclear()
        FeatureManager.preclear()
        registerIssuer2ConfigDecoders()

        ConfigManager.preloadAndRegisterConfig(
            "issuer-service",
            Issuer2ServiceConfig(baseUrl = "http://localhost"),
        )
        ConfigManager.preloadAndRegisterConfig(
            "authentication-service",
            AuthenticationServiceConfig(),
        )
        ConfigManager.preloadAndRegisterConfig(
            "credential-issuer-metadata",
            Issuer2MetadataConfig(
                credentialConfigurations = mapOf(
                    CREDENTIAL_CONFIGURATION_ID to json.parseToJsonElement(
                        """
                        {
                          "format": "jwt_vc_json",
                          "cryptographic_binding_methods_supported": ["jwk", "did:key", "did:jwk", "did:web"],
                          "credential_signing_alg_values_supported": ["ES256"],
                          "proof_types_supported": {
                            "jwt": {
                              "proof_signing_alg_values_supported": ["ES256"]
                            }
                          },
                          "credential_definition": {
                            "type": ["VerifiableCredential", "OpenBadgeCredential"]
                          }
                        }
                        """.trimIndent()
                    ),
                ),
            )
        )
        ConfigManager.preloadAndRegisterConfig(
            "issuer2-profiles",
            Issuer2ProfilesConfig(
                profiles = mapOf(
                    PROFILE_ID to CredentialProfileConfig(
                        name = "University Degree",
                        credentialConfigurationId = CREDENTIAL_CONFIGURATION_ID,
                        issuerKey = defaultIssuerKey(),
                        credentialData = credentialData(),
                        mapping = credentialMapping(),
                    )
                ),
            )
        )
        ConfigManager.loadConfigs()
    }

    private fun defaultIssuerKey(): JsonObject = buildJsonObject {
        putJsonObject("jwk") {
            put("kty", "EC")
            put("d", "KJ4k3Vcl5Sj9Mfq4rrNXBm2MoPoY3_Ak_PIR_EgsFhQ")
            put("crv", "P-256")
            put("x", "G0RINBiF-oQUD3d5DGnegQuXenI29JDaMGoMvioKRBM")
            put("y", "ed3eFGs2pEtrp7vAZ7BLcbrUtpKkYWAT2JPUQK4lN4E")
        }
        put("type", "jwk")
    }

    private fun credentialData(): JsonObject = buildJsonObject {
        put("@context", buildJsonArray {
            add("https://www.w3.org/2018/credentials/v1")
        })
        put("type", buildJsonArray {
            add("VerifiableCredential")
            add("OpenBadgeCredential")
        })
        putJsonObject("credentialSubject") {
            put("id", "did:example:holder")
        }
    }

    private fun credentialMapping(): JsonObject = buildJsonObject {
        put("id", "<uuid>")
        putJsonObject("issuer") {
            put("id", "<issuerDid>")
        }
        put("issuanceDate", "<timestamp>")
    }

    private fun configuredIssuerBaseUrl(): String =
        ConfigManager.getConfig<Issuer2ServiceConfig>().openId4VciBaseUrl()

    private fun runtimeOverridesForConfiguredProfile(profileId: String): CredentialOfferRuntimeOverrides? =
        when (profileId) {
            OPEN_BADGE_PROFILE_ID -> CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject {
                    putJsonObject("credentialSubject") {
                        putJsonObject("achievement") {
                            put("name", "Computer Science")
                        }
                    }
                },
            )

            ISO_MDL_PROFILE_ID -> CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject {
                    putJsonObject("org.iso.18013.5.1") {
                        put("family_name", "Doe")
                        put("given_name", "Jane")
                        put("resident_address", "Example Street 1, Vienna")
                    }
                },
            )

            else -> null
        }

    private fun assertStringConversion(
        entriesConfig: Map<String, JsonElementToCborMappingConfig>,
        field: String,
        expectedConversion: StringToCborTypeConversion,
    ) {
        val fieldMapping = assertIs<JsonStringToCborMappingConfig>(
            assertNotNull(entriesConfig[field], "Expected mDOC mapping for $field")
        )
        assertEquals(expectedConversion, fieldMapping.conversionType)
    }

    private companion object {
        const val PROFILE_ID = "openBadgeCredential"
        const val CREDENTIAL_CONFIGURATION_ID = "OpenBadgeCredential_jwt_vc_json"
        const val ISSUER_BASE_URL = "http://localhost/openid4vci"
        const val OPEN_BADGE_PROFILE_ID = "openBadgeCredential"
        const val ISO_MDL_PROFILE_ID = "isoMdl"
        const val ISO_PHOTO_ID_PROFILE_ID = "isoPhotoId"
        const val ISO_PHOTO_ID_COMMON_NAMESPACE_ID = "org.iso.23220.1"
        const val ISO_PHOTO_ID_CONFIGURATION_ID = "org.iso.23220.photoid.1"
        const val IDENTITY_SD_JWT_PROFILE_ID = "identityCredentialSdJwt"
        const val EHIC_SD_JWT_PROFILE_ID = "ehicSdJwt"
        const val EU_AGE_VERIFICATION_PROFILE_ID = "euAgeVerificationMdoc"
        const val SCA_PAYMENT_TRANSACTION_DATA_TYPE = "urn:eudi:sca:payment:1"
        const val TX_CODE_VALUE = "123456"
        const val TWO_MINUTES_SECONDS = 120L

        val TX_CODE = TxCode(
            inputMode = "numeric",
            length = 6,
            description = "Enter the PIN shown by the issuer",
        )

        val configFiles: List<Pair<String, KClass<out WaltConfig>>> = listOf(
            "issuer-service" to Issuer2ServiceConfig::class,
            "authentication-service" to AuthenticationServiceConfig::class,
            "credential-issuer-metadata" to Issuer2MetadataConfig::class,
            "issuer2-profiles" to Issuer2ProfilesConfig::class,
        )
    }
}
