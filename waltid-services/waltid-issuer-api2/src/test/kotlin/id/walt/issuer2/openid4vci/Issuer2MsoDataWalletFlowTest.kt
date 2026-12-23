package id.walt.issuer2.openid4vci

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.commons.config.ConfigManager
import id.walt.credentials.issuance.CredentialDataMergeUtils.mdocNamespaceMapping
import id.walt.credentials.issuance.InstantClock
import id.walt.credentials.issuance.IssuanceClock
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.utils.JweUtils
import id.walt.issuer2.repository.openid4vci.ConfiguredPreAuthorizedCodeRepository
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.models.CredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferCredential
import id.walt.issuer2.models.MultiCredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferCreateResponse
import id.walt.issuer2.models.CredentialOfferRuntimeOverrides
import id.walt.issuer2.testsupport.Issuer2AuthorizationRequestMode
import id.walt.issuer2.testsupport.Issuer2CredentialScenario
import id.walt.issuer2.testsupport.Issuer2CredentialScenarios
import id.walt.issuer2.testsupport.Issuer2TxCodeMode
import id.walt.issuer2.testsupport.Issuer2WalletFlowDriver
import id.walt.issuer2.testsupport.MetadataCertificateFixture
import id.walt.issuer2.testsupport.apiClient
import id.walt.issuer2.testsupport.assertBearerAccessToken
import id.walt.issuer2.testsupport.assertIsoMdlCredentialPayload
import id.walt.issuer2.testsupport.assertRefreshToken
import id.walt.issuer2.testsupport.assertSessionStatus
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.issuer2.testsupport.createIssuer2ClientAttestationTestMaterial
import id.walt.issuer2.testsupport.createWalletFlowCredentialOffer
import id.walt.issuer2.testsupport.credentialRequest
import id.walt.issuer2.testsupport.getSession
import id.walt.issuer2.testsupport.installIssuer2WithConfigFiles
import id.walt.issuer2.testsupport.listSessions
import id.walt.cose.coseCompliantCbor
import id.walt.commons.util.Base64Utils.decodeFromBase64Url
import id.walt.issuer2.testsupport.mdocValidityInfo
import id.walt.issuer2.utils.JsonObjectPathMapper
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.verification.MdocCertificateProfile
import id.walt.mdoc.verification.verifyIssuerAuthentication
import id.walt.mdoc.verification.verifyMdocCertificateProfile
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.mso.ValidityInfo
import id.walt.mdoc.issuance.MsoData
import id.walt.mdoc.issuance.roundMdocTimestampDownToTwelveHours
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.IssuerStateMode
import id.walt.openid4vci.metadata.issuer.BatchCredentialIssuance
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRecord
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.URLBuilder
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class Issuer2MsoDataWalletFlowTest {

    private enum class MdlIssuanceMode(val proofCount: Int) {
        PLAIN(1),
        ENCRYPTED(1),
        BATCH(2),
    }

    @AfterEach
    fun tearDown() {
        clearIssuer2TestEnvironment()
    }

    @Test
    fun issuedMdocUsesDefaultValidityWhenMsoDataIsOmitted() = testApplication {
        pinIssuanceClock(SAMPLE_ISSUANCE)
        val payload = issueIsoMdlCredential(configureProfiles = { config ->
            val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
            config.copy(profiles = config.profiles + (id to config.profiles.getValue(id).copy(msoData = null)))
        })
        val issued = decodeIssuerSigned(payload)
        val validity = issued.decodeMobileSecurityObject().validityInfo
        val leaf = assertNotNull(issued.issuerAuth.unprotected.x5chain).first()
        val signerExpiry = X509CertificateUtil.parseCertificateDerEncoded(ByteString(leaf.rawBytes)).data.validity.notAfter
        assertTrue(validity.validUntil <= signerExpiry)
        assertEquals(validity.signed.epochSeconds, validity.validFrom.epochSeconds)
        assertTrue(validity.validUntil - validity.signed in (364.days..366.days))
        assertTwelveHourUtcBoundary(validity.validUntil)
        assertNull(validity.expectedUpdate)
    }

    @Test
    fun bundledPidOfferProducesAnAutomaticallyValidPidSigner() = testApplication {
        installIssuer2WithConfigFiles()
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        val issued = decodeIssuerSigned(apiClient().issueMdocCredential(null, scenario))
        val document = Document(scenario.credentialConfigurationId, issued, null)
        verifyIssuerAuthentication(document)
        assertEquals(MdocCertificateProfile.ETSI_PID, verifyMdocCertificateProfile(document))
    }

    @Test
    fun bundledPidIssuesThroughTheDocumentSignerExpiry() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles()
        val profile = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(scenario.profileId)
        val leaf = X509CertificateUtil.parseCertificatePem(assertNotNull(profile.x5Chain).first())
        val end = leaf.data.validity.notAfter
        pinIssuanceClock(end - 7.days)
        val client = apiClient()
        val lastSecond = end - 1.seconds
        for (mso in listOf(null, MsoData(validUntil = end.toString()), MsoData(validFrom = lastSecond.toString()))) {
            val payload = client.issueMdocCredential(mso?.let { CredentialOfferRuntimeOverrides(msoData = it) }, scenario)
            val issued = decodeIssuerSigned(payload)
            assertEquals(leaf.encodedDer, ByteString(assertNotNull(issued.issuerAuth.unprotected.x5chain).first().rawBytes))
            val msoObject = issued.decodeMobileSecurityObject()
            assertEquals(scenario.credentialConfigurationId, msoObject.docType)
            val validity = msoObject.validityInfo
            assertEquals(end, validity.validUntil)
            if (mso?.validFrom != null) assertEquals(lastSecond, validity.validFrom)
        }
    }

    @Test
    fun offerRejectsKnownEmptyMdocWindowsBeforeSavingASession() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles()
        val profile = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(scenario.profileId)
        val end = X509CertificateUtil.parseCertificatePem(assertNotNull(profile.x5Chain).first()).data.validity.notAfter
        val signingWindow = roundMdocTimestampDownToTwelveHours(end - 7.days)
        val now = signingWindow + 60.seconds
        pinIssuanceClock(now)
        val client = apiClient()
        val fixedEnd = (end - 1.days).toString()
        for ((msoData, expectedMessage) in listOf(
            MsoData(validFrom = (signingWindow - 120.seconds).toString(), validUntil = (signingWindow + 1.hours).toString()) to
                    "validFrom cannot be before the MSO signed time",
            MsoData(validUntil = "<timestamp>") to "must be after the issuance time",
            MsoData(validUntil = "<timestamp-in:0s>") to "must be after the issuance time",
            MsoData(validUntil = "<timestamp-before:1d>") to "must be after the issuance time",
            MsoData(validFrom = end.toString()) to "must be after validFrom",
            MsoData(validFrom = (end + 1.seconds).toString()) to "must be after validFrom",
            MsoData(validFrom = fixedEnd, validUntil = fixedEnd) to "must be after validFrom",
            MsoData(validUntil = (now - 1.seconds).toString()) to "must be after the issuance time",
        )) {
            client.assertOfferRejected(scenario.profileId, CredentialOfferRuntimeOverrides(msoData = msoData), expectedMessage)
        }
        assertTrue(client.listSessions().isEmpty())
    }

    @Test
    fun offerRejectsRoundedExpiryWhenNoFutureBoundaryIsReachable() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        val end = "2027-01-02T07:25:00Z"
        val chain = MetadataCertificateFixture(
            notBefore = java.time.Instant.parse("2027-01-01T00:00:00Z"),
            notAfter = java.time.Instant.parse(end),
        ).config().certificateChainPem
        installIssuer2WithConfigFiles(configureProfilesConfig = { config ->
            val profile = config.profiles.getValue(scenario.profileId).copy(x5Chain = chain, msoData = null)
            config.copy(profiles = config.profiles + (scenario.profileId to profile))
        })
        var now = Instant.parse("2027-01-02T06:00:00Z")
        application {
            intercept(ApplicationCallPipeline.Plugins) {
                withContext(IssuanceClock(now)) { proceed() }
            }
        }
        val client = apiClient()
        val relative = CredentialOfferRuntimeOverrides(msoData = MsoData(validUntil = "<timestamp-in:1h>"))
        client.assertOfferRejected(scenario.profileId, relative, "must be after validFrom")
        assertTrue(client.listSessions().isEmpty())

        for (overrides in listOf(CredentialOfferRuntimeOverrides(msoData = MsoData(validUntil = end)), null)) {
            client.createWalletFlowCredentialOffer(
                scenario, AuthenticationMethod.PRE_AUTHORIZED, txCodeMode = Issuer2TxCodeMode.NONE,
                runtimeOverrides = overrides,
            )
        }
        // The evaluated expiry is still before midnight. Redemption can move it to the next boundary.
        now = Instant.parse("2027-01-01T22:59:59Z")
        client.createWalletFlowCredentialOffer(
            scenario, AuthenticationMethod.PRE_AUTHORIZED, txCodeMode = Issuer2TxCodeMode.NONE,
            runtimeOverrides = relative,
        )
        assertEquals(3, client.listSessions().size)
    }

    @Test
    fun offerRequiresAParseableMdocChainBeforeSavingASession() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles(configureProfilesConfig = { config ->
            val profile = config.profiles.getValue(scenario.profileId).copy(x5Chain = null)
            config.copy(profiles = config.profiles + (scenario.profileId to profile))
        })
        val chain = ConfigManager.getConfig<Issuer2ProfilesConfig>().defaultMdocIssuerX5chain
        val sample = "incomplete-certificate-fixture"
        val client = apiClient()
        for ((override, message) in listOf(
            null to "must contain a document signer certificate",
            emptyList<String>() to "must contain a document signer certificate",
            listOf(sample) to "contains an invalid certificate",
            (chain + sample) to "contains an invalid certificate",
        )) {
            val body = client.assertOfferRejected(scenario.profileId, CredentialOfferRuntimeOverrides(x5Chain = override), message)
            assertFalse(sample in body)
        }
        assertTrue(client.listSessions().isEmpty())
    }

    @Test
    fun offerRejectsLateProfileAndOverrideBeforeSavingTheSession() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles(configureProfilesConfig = { config ->
            val profile = config.profiles.getValue(scenario.profileId)
            val lateProfile = profile.copy(msoData = MsoData(validUntil = "<timestamp-in:30d>"))
            config.copy(profiles = config.profiles + (scenario.profileId to lateProfile))
        })
        val profile = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(scenario.profileId)
        val end = X509CertificateUtil.parseCertificatePem(assertNotNull(profile.x5Chain).first()).data.validity.notAfter
        pinIssuanceClock(end - 7.days)
        val client = apiClient()
        val atLimit = CredentialOfferRuntimeOverrides(msoData = MsoData(validUntil = end.toString()))
        val pastLimit = MsoData(validUntil = Instant.fromEpochSeconds(end.epochSeconds, 1).toString())
        val shorterSigner = MetadataCertificateFixture(
            notBefore = java.time.Instant.parse((end - 4.days).toString()),
            notAfter = java.time.Instant.parse((end - 1.days).toString()),
        )
        val shortChain = shorterSigner.config().certificateChainPem
        val invalidOverrides = listOf(
            null,
            CredentialOfferRuntimeOverrides(msoData = pastLimit),
            atLimit.copy(x5Chain = shortChain),
            CredentialOfferRuntimeOverrides(x5Chain = shortChain, msoData = MsoData(validUntil = "<timestamp-in:4d>")),
        )
        for (overrides in invalidOverrides) {
            val response = client.post("/issuer2/credential-offers") {
                contentType(ContentType.Application.Json)
                setBody(MultiCredentialOfferCreateRequest(
                    credentials = listOf(
                        CredentialOfferCredential(scenario.profileId, atLimit),
                        CredentialOfferCredential(scenario.profileId, overrides),
                    ),
                    authMethod = AuthenticationMethod.AUTHORIZED,
                    issuerStateMode = IssuerStateMode.INCLUDE,
                    expiresInSeconds = 5.days.inWholeSeconds,
                ))
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue(body.contains("msoData.validUntil must be on or before the document signer certificate notAfter"), body)
            assertTrue(client.listSessions().isEmpty())
        }
        val issued = client.issueMdocCredential(atLimit, scenario)
        assertEquals(end, mdocValidityInfo(issued).validUntil)
    }

    @Test
    fun mdocOfferRequiresSignerActivationBeforeItsDeadline() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles()
        val profile = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(scenario.profileId)
        val signer = X509CertificateUtil.parseCertificatePem(assertNotNull(profile.x5Chain).first())
        val untilSignerActivation = 120.seconds
        val offeredAt = signer.data.validity.notBefore - untilSignerActivation
        pinIssuanceClock(offeredAt)
        val client = apiClient()
        suspend fun offer(lifetime: Long, method: AuthenticationMethod = AuthenticationMethod.PRE_AUTHORIZED) = client.post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(CredentialOfferCreateRequest(
                profileId = scenario.profileId,
                authMethod = method,
                expiresInSeconds = lifetime,
            ))
        }
        for (lifetime in listOf(60L, untilSignerActivation.inWholeSeconds)) {
            val response = offer(lifetime)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue("Document signer must be valid before the offer expires" in response.bodyAsText())
            assertTrue(client.listSessions().isEmpty())
        }
        val overlapping = offer(untilSignerActivation.inWholeSeconds + 1)
        assertEquals(HttpStatusCode.Created, overlapping.status, overlapping.bodyAsText())
        assertEquals(HttpStatusCode.Created, offer(-1L, AuthenticationMethod.AUTHORIZED).status)

        val wallet = Issuer2WalletFlowDriver(client)
        val resolved = wallet.resolve(overlapping.body<CredentialOfferCreateResponse>())
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val proofs = wallet.buildJwtProofs(resolved.issuerMetadata, scenario.credentialConfigurationId, includeDidInProof = false)
        val redemption = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token)
            contentType(ContentType.Application.Json)
            setBody(credentialRequest(scenario.credentialConfigurationId, proofs))
        }
        val error = redemption.body<JsonObject>()
        assertEquals(HttpStatusCode.BadRequest, redemption.status, error.toString())
        assertEquals(JsonPrimitive("credential_request_denied"), error["error"])
        assertNull(error["credentials"])
    }

    @Test
    fun credentialEndpointDeniesMdocWindowsThatBecomeInvalidAtRedemption() = testApplication {
        val scenario = Issuer2CredentialScenarios.configured.single { it.profileId == "eudiPidMdoc" }
        installIssuer2WithConfigFiles()
        val profile = ConfigManager.getConfig<Issuer2ProfilesConfig>().profiles.getValue(scenario.profileId)
        val end = X509CertificateUtil.parseCertificatePem(assertNotNull(profile.x5Chain).first()).data.validity.notAfter
        var now = end - 30.days
        application {
            intercept(ApplicationCallPipeline.Plugins) {
                withContext(IssuanceClock(now)) { proceed() }
            }
        }
        val client = apiClient()
        val wallet = Issuer2WalletFlowDriver(client)
        // A generated validFrom is recorded at a 12-hour boundary. An explicit expiry is checked before rounding.
        val firstInvalidStart = roundMdocTimestampDownToTwelveHours(end - 1.seconds) + 12.hours
        val midWindow = roundMdocTimestampDownToTwelveHours(end - 7.days) + 6.hours
        val nextBoundary = midWindow + 6.hours
        val fixedStart = MsoData(
            validFrom = (nextBoundary - 2.seconds).toString(),
            validUntil = (nextBoundary + 1.hours).toString(),
        )
        now = nextBoundary - 1.seconds
        val issued = client.issueMdocCredential(CredentialOfferRuntimeOverrides(msoData = fixedStart), scenario)
        assertEquals(nextBoundary + 1.hours, mdocValidityInfo(issued).validUntil)
        val offers = listOf(
            MsoData(validUntil = "<timestamp-in:30d>") to (end - 30.days),
            MsoData(validFrom = "<timestamp-in:30d>") to (firstInvalidStart - 30.days - 1.seconds),
            MsoData(validUntil = (midWindow + 1.seconds).toString()) to midWindow,
            MsoData(validFrom = midWindow.toString(), validUntil = (nextBoundary - 1.seconds).toString()) to (nextBoundary - 2.seconds),
            fixedStart to (nextBoundary - 2.seconds),
            MsoData() to (end - 1.seconds),
        )
        for ((msoData, offerTime) in offers) {
            now = offerTime
            val offer = client.createWalletFlowCredentialOffer(
                scenario, AuthenticationMethod.PRE_AUTHORIZED, txCodeMode = Issuer2TxCodeMode.NONE,
                runtimeOverrides = CredentialOfferRuntimeOverrides(msoData = msoData),
            )
            val resolved = wallet.resolve(offer)
            val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
            val proofs = wallet.buildJwtProofs(resolved.issuerMetadata, scenario.credentialConfigurationId, includeDidInProof = false)
            now += 2.seconds
            val response = client.post(resolved.issuerMetadata.credentialEndpoint) {
                bearerAuth(token.access_token)
                contentType(ContentType.Application.Json)
                setBody(credentialRequest(scenario.credentialConfigurationId, proofs))
            }
            val error = response.body<JsonObject>()
            assertEquals(HttpStatusCode.BadRequest, response.status, error.toString())
            assertEquals(JsonPrimitive("credential_request_denied"), error["error"])
            assertNull(error["credentials"])
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun issuedMdocRoundsRuntimeMsoDataFunctions() = testApplication {
        val now = SAMPLE_ISSUANCE
        pinIssuanceClock(now)
        val payload = issueIsoMdlCredential(
            CredentialOfferRuntimeOverrides(
                msoData = MsoData(
                    validFrom = "<timestamp>",
                    validUntil = "<timestamp-in:365d>",
                    expectedUpdate = "<timestamp-in:180d>",
                )
            )
        )

        val signed = decodeIssuerSigned(payload)
        val claims = assertNotNull(signed.namespaces?.get(ISO_MDL_NAMESPACE))
            .entries.associate { it.value.elementIdentifier to it.value.elementValue }
        val portrait = assertIs<CborByteString>(claims["portrait"]).toByteArray()
        assertEquals(192, assertNotNull(javax.imageio.ImageIO.read(portrait.inputStream())).width)
        assertEquals(2, assertIs<CborArray>(claims["driving_privileges"]).size)

        val validity = signed.decodeMobileSecurityObject().validityInfo
        assertTrue(validity.validFrom - now in (-2.days..2.days))
        assertEquals(validity.signed, validity.validFrom)
        assertTwelveHourUtcBoundary(validity.validUntil)
        assertTrue(validity.validUntil - validity.validFrom in (364.days..366.days))
        val expectedUpdate = assertNotNull(validity.expectedUpdate)
        assertTwelveHourUtcBoundary(expectedUpdate)
        assertTrue(expectedUpdate - validity.validFrom in (179.days..181.days))
    }

    @Test
    fun issuedMdocUsesStaticRuntimeMsoData() = testApplication {
        pinIssuanceClock(SAMPLE_ISSUANCE)
        val validFrom = SAMPLE_ISSUANCE + 1.days
        val validUntil = validFrom + 240.days
        val expectedUpdate = validFrom.plus(180.days)
        val validity = issueIsoMdl(
            CredentialOfferRuntimeOverrides(
                msoData = MsoData(
                    validFrom = validFrom.toString(),
                    validUntil = validUntil.toString(),
                    expectedUpdate = expectedUpdate.toString(),
                )
            )
        )

        assertEquals(validFrom.epochSeconds, validity.validFrom.epochSeconds)
        assertEquals(validUntil.epochSeconds, validity.validUntil.epochSeconds)
        assertEquals(expectedUpdate.epochSeconds, validity.expectedUpdate?.epochSeconds)
    }

    @Test
    fun issuedMdocAcceptsExpectedUpdateBeforeValidityWindow() =
        assertExpectedUpdateOutsideValidityWindow("2027-01-05T00:00:00Z")

    @Test
    fun issuedMdocAcceptsExpectedUpdateAfterValidityWindow() =
        assertExpectedUpdateOutsideValidityWindow("2027-02-15T00:00:00Z")

    private fun assertExpectedUpdateOutsideValidityWindow(expectedUpdate: String) = testApplication {
        pinIssuanceClock(Instant.parse("2027-01-01T04:05:06.987Z"))
        val validity = issueIsoMdl(CredentialOfferRuntimeOverrides(
            msoData = MsoData(
                validFrom = "2027-01-10T00:00:00Z",
                validUntil = "2027-02-10T00:00:00Z",
                expectedUpdate = expectedUpdate,
            ),
        ))

        assertEquals("2027-01-01T00:00:00Z", validity.signed.toString())
        assertEquals("2027-01-10T00:00:00Z", validity.validFrom.toString())
        assertEquals("2027-02-10T00:00:00Z", validity.validUntil.toString())
        assertEquals(expectedUpdate, validity.expectedUpdate.toString())
    }

    @Test
    fun issuedMdocAppliesNamespaceDateMapping() = testApplication {
        val credentialPayload = issueIsoMdlCredential(
            CredentialOfferRuntimeOverrides(
                mapping = buildJsonObject {
                    putJsonObject(ISO_MDL_NAMESPACE) {
                        put("issue_date", JsonPrimitive("<date>"))
                        put("expiry_date", JsonPrimitive("<date-in:365d>"))
                        put("issuing_authority", JsonPrimitive("<issuerId>"))
                    }
                }
            )
        )
        val namespace = mdocNamespaceJson(credentialPayload, ISO_MDL_NAMESPACE)
        val issueDate = assertNotNull(namespace["issue_date"]).jsonPrimitive.content
        val expiryDate = assertNotNull(namespace["expiry_date"]).jsonPrimitive.content
        assertEquals(10, issueDate.length, issueDate)
        assertEquals(10, expiryDate.length, expiryDate)
        assertTrue(expiryDate > issueDate)
        assertTrue(assertNotNull(namespace["issuing_authority"]).jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun offerRejectsAgeOverrideInconsistentWithInheritedBirthDateAndValidity() = testApplication {
        installIssuer2WithConfigFiles(configureProfilesConfig = { config ->
            val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
            val profile = config.profiles.getValue(id)
            val mdlData = profile.credentialData.getValue(ISO_MDL_NAMESPACE).jsonObject
            val updatedProfile = profile.copy(
                msoData = MsoData(validFrom = "2027-08-25T00:00:00Z"),
                credentialData = JsonObject(profile.credentialData + (
                    ISO_MDL_NAMESPACE to JsonObject(mdlData + ("age_in_years" to JsonPrimitive(39)))
                )),
            )
            config.copy(profiles = config.profiles + (id to updatedProfile))
        })
        val client = apiClient()
        client.assertOfferRejected(
            profileId = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID,
            overrides = CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject {
                    putJsonObject(ISO_MDL_NAMESPACE) { put("age_in_years", 38) }
                },
            ),
            expectedMessage = "credentialData.$ISO_MDL_NAMESPACE.age_in_years must be 39",
        )
        assertTrue(client.listSessions().isEmpty())
    }

    @Test
    fun suppliedMdlAgeIsCheckedAgainstTheUtcValidityDateAtSigning() = testApplication {
        val beforeBirthday = Instant.parse("2027-08-24T23:59:59Z")
        val birthday = Instant.parse("2027-08-25T00:00:00Z")
        var issuedAt = Instant.parse("2026-11-25T12:00:00Z")
        val clock = object : Clock {
            override fun now(): Instant = issuedAt
        }
        application {
            intercept(ApplicationCallPipeline.Plugins) {
                withContext(IssuanceClock(clock)) { proceed() }
            }
        }

        val certificate = MetadataCertificateFixture(
            notBefore = java.time.Instant.parse("2026-11-01T00:00:00Z"),
            notAfter = java.time.Instant.parse("2029-01-01T00:00:00Z"),
        ).config()
        val key = JWKKey.importPEM(certificate.privateKeyPem).getOrThrow().exportJWKObject()
        val issuerEncryptionKey = JWKKey.generate(KeyType.secp256r1)
        val walletEncryptionKey = JWKKey.generate(KeyType.secp256r1)
        installIssuer2WithConfigFiles(configureServiceConfig = {
            it.copy(
                batchCredentialIssuance = BatchCredentialIssuance(batchSize = 2),
                credentialEncryptionKey = KeySerialization.serializeKey(issuerEncryptionKey),
            )
        }, configureProfilesConfig = { config ->
            val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
            val profile = config.profiles.getValue(id).copy(
                issuerKey = buildJsonObject {
                    put("type", "jwk")
                    put("jwk", key)
                },
                x5Chain = certificate.certificateChainPem,
            )
            config.copy(profiles = config.profiles + (id to profile))
        })

        val client = apiClient()
        val walletFlow = Issuer2WalletFlowDriver(client)
        suspend fun offer(overrides: CredentialOfferRuntimeOverrides? = null) = client.createWalletFlowCredentialOffer(
            scenario = Issuer2CredentialScenarios.isoMdl,
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            txCodeMode = Issuer2TxCodeMode.NONE,
            runtimeOverrides = overrides,
        )

        fun assertSignedMdl(payload: JsonObject, age: Int?, validFrom: Instant) {
            assertIsoMdlCredentialPayload(payload)
            val issuerSigned = decodeIssuerSigned(payload)
            assertEquals(validFrom, issuerSigned.decodeMobileSecurityObject().validityInfo.validFrom)
            val namespace = issuerSigned.namespacesToJson().getValue(ISO_MDL_NAMESPACE).jsonObject
            assertEquals(age?.let(::JsonPrimitive), namespace["age_in_years"])
            assertNull(namespace["signature_usual_mark"])
            assertEquals(JsonPrimitive("AT"), namespace["nationality"])
            val signedElements = assertNotNull(issuerSigned.namespaces?.get(ISO_MDL_NAMESPACE)).entries
            assertTrue(signedElements.none { it.value.elementIdentifier.startsWith("biometric_template_") })
        }

        suspend fun redeem(
            offer: CredentialOfferCreateResponse,
            age: Int?,
            validFrom: Instant,
            mode: MdlIssuanceMode = MdlIssuanceMode.PLAIN,
        ) {
            val resolved = walletFlow.resolve(offer)
            val token = walletFlow.exchangePreAuthorizedCode(resolved, txCode = null)
            val configurationId = resolved.offer.credentialConfigurationIds.single()
            val proofs = walletFlow.buildJwtProofs(resolved.issuerMetadata, configurationId, includeDidInProof = false)
            val requestProofs = if (mode == MdlIssuanceMode.BATCH) {
                val second = walletFlow.buildJwtProofs(resolved.issuerMetadata, configurationId, includeDidInProof = false)
                proofs.copy(jwt = requireNotNull(proofs.jwt) + requireNotNull(second.jwt))
            } else {
                proofs
            }
            val request = credentialRequest(configurationId, requestProofs)
            val encryptedRequest = if (mode == MdlIssuanceMode.ENCRYPTED) {
                val encryption = buildJsonObject {
                    put("jwk", JsonObject(walletEncryptionKey.getPublicKey().exportJWKObject() + mapOf(
                        "alg" to JsonPrimitive(CredentialEncryptionProfile.ALG_ECDH_ES),
                        "use" to JsonPrimitive(CredentialEncryptionProfile.KEY_USE_ENC),
                    )))
                    put("enc", CredentialEncryptionProfile.ENC_A128GCM)
                }
                JweUtils.toJWE(
                    payload = JsonObject(request + ("credential_response_encryption" to encryption)),
                    jwk = issuerEncryptionKey.getPublicKey().exportJWK(),
                    alg = CredentialEncryptionProfile.ALG_ECDH_ES,
                    enc = CredentialEncryptionProfile.ENC_A128GCM,
                    headerParams = mapOf("kid" to JsonPrimitive(issuerEncryptionKey.getKeyId())),
                )
            } else {
                null
            }
            val response = client.post(resolved.issuerMetadata.credentialEndpoint) {
                bearerAuth(token.access_token)
                if (encryptedRequest != null) {
                    contentType(ContentType.parse(CredentialEncryptionProfile.MEDIA_TYPE_JWT))
                    setBody(encryptedRequest)
                } else {
                    contentType(ContentType.Application.Json)
                    setBody(request)
                }
            }

            assertEquals(HttpStatusCode.OK, response.status, "$mode: ${response.bodyAsText()}")
            val payload = if (mode == MdlIssuanceMode.ENCRYPTED) {
                assertEquals(CredentialEncryptionProfile.MEDIA_TYPE_JWT, response.contentType()?.withoutParameters()?.toString())
                JweUtils.parseJWE(response.bodyAsText(), walletEncryptionKey.exportJWK()).payload
            } else {
                response.body<JsonObject>()
            }
            val credentials = payload.getValue("credentials").jsonArray
            assertEquals(mode.proofCount, credentials.size, "$mode credential count")
            credentials.forEach { credential ->
                assertSignedMdl(JsonObject(mapOf("credentials" to JsonArray(listOf(credential)))), age, validFrom)
            }
        }

        fun overrides(age: Int, validFrom: Instant? = null) = CredentialOfferRuntimeOverrides(
            credentialData = buildJsonObject {
                putJsonObject(ISO_MDL_NAMESPACE) { put("age_in_years", age) }
            },
            msoData = validFrom?.let { MsoData(validFrom = it.toString()) },
        )
        val crossingBirthday = offer(overrides(age = 38))
        redeem(offer(), age = null, validFrom = issuedAt)
        issuedAt = beforeBirthday
        for (mode in MdlIssuanceMode.entries) {
            redeem(offer(), age = null, validFrom = Instant.parse("2027-08-24T12:00:00Z"), mode = mode)
        }
        redeem(
            offer(overrides(age = 38, validFrom = beforeBirthday)),
            age = 38,
            validFrom = beforeBirthday,
        )
        redeem(
            offer(overrides(age = 39, validFrom = birthday)),
            age = 39,
            validFrom = birthday,
        )
        issuedAt = birthday
        for (mode in MdlIssuanceMode.entries) {
            redeem(offer(), age = null, validFrom = birthday, mode = mode)
        }
        val resolved = walletFlow.resolve(crossingBirthday)
        val token = walletFlow.exchangePreAuthorizedCode(resolved, txCode = null)
        val configurationId = resolved.offer.credentialConfigurationIds.single()
        val proofs = walletFlow.buildJwtProofs(resolved.issuerMetadata, configurationId, includeDidInProof = false)
        val rejected = client.post(resolved.issuerMetadata.credentialEndpoint) {
            bearerAuth(token.access_token)
            contentType(ContentType.Application.Json)
            setBody(credentialRequest(configurationId, proofs))
        }
        val body = rejected.bodyAsText()
        assertEquals(HttpStatusCode.InternalServerError, rejected.status, body)
        assertTrue(body.contains("server_error"), body)
        val documentedOffer = Issuer2RequestExamples.preAuthorizedMdlOfferWithAgeOverride(LocalDate.parse("2027-08-25"))
        val documentedOverrides = assertNotNull(documentedOffer.runtimeOverrides)
        assertNull(documentedOverrides.msoData)
        redeem(offer(documentedOverrides), age = 36, validFrom = birthday)
        val nextBirthday = Instant.parse("2027-08-26T00:00:00Z")
        redeem(
            offer(
                assertNotNull(Issuer2RequestExamples.preAuthorizedMdlOfferWithAgeOverride(LocalDate.parse("2027-08-26")).runtimeOverrides)
                    .copy(msoData = MsoData(validFrom = nextBirthday.toString())),
            ),
            age = 37,
            validFrom = nextBirthday,
        )
        redeem(
            offer(CredentialOfferRuntimeOverrides(
                mapping = buildJsonObject {
                    putJsonObject(ISO_MDL_NAMESPACE) {
                        put("age_in_years", 36)
                        put("birth_date", "1990-08-26")
                    }
                },
            )),
            age = 36,
            validFrom = birthday,
        )
    }

    @Test
    fun offerRejectsMsoValidityFieldsInMapping() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        client.assertOfferRejected(
            profileId = Issuer2CredentialScenarios.isoMdl.profileId,
            overrides = CredentialOfferRuntimeOverrides(
                mapping = buildJsonObject {
                    put("validFrom", JsonPrimitive("<timestamp-before:30d>"))
                    put("validUntil", JsonPrimitive("<timestamp-in:10d>"))
                },
            ),
            expectedMessage = "msoData.validFrom",
        )
        assertTrue(client.listSessions().isEmpty())
    }

    @Test
    fun authorizedMdocOfferAllowsANamespaceSuppliedByExternalIdentityClaims() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val scenario = Issuer2CredentialScenarios.isoMdl
        val mapping = buildJsonObject {
            putJsonObject(ISO_MDL_NAMESPACE) { put("issuing_authority", "<issuerId>") }
        }
        val offer = client.createWalletFlowCredentialOffer(
            scenario = scenario,
            authenticationMethod = AuthenticationMethod.AUTHORIZED,
            issuerStateMode = IssuerStateMode.INCLUDE,
            runtimeOverrides = CredentialOfferRuntimeOverrides(
                credentialData = buildJsonObject { put(ISO_MDL_NAMESPACE, "pending") },
                mapping = mapping,
                idTokenClaimsMapping = mapOf("$.mdl" to "$.['$ISO_MDL_NAMESPACE']"),
            ),
        )

        val issuance = client.getSession(offer.offerId).issuanceRequests.single()
        val claims = buildJsonObject {
            putJsonObject("mdl") { put("given_name", "Jane") }
        }
        val populatedData = JsonObjectPathMapper.fromSourceToDestinationJsonPathsMap(
            source = claims,
            destination = issuance.credentialData,
            jsonPathMapConfig = assertNotNull(issuance.idTokenClaimsMapping),
        )
        assertEquals(claims.getValue("mdl"), populatedData.getValue(ISO_MDL_NAMESPACE))
        assertEquals(mapping, assertNotNull(issuance.mapping).mdocNamespaceMapping(populatedData))
    }

    @Test
    fun preAuthorizedOfferRejectsBirthDateAvailableOnlyFromLogin() = testApplication {
        pinIssuanceClock()
        val codeStore = ConfiguredPreAuthorizedCodeRepository()
        var savedCodes = 0
        val recordingStore = object : PreAuthorizedCodeRepository by codeStore {
            override suspend fun save(record: PreAuthorizedCodeRecord) {
                codeStore.save(record)
                savedCodes++
            }
        }
        installIssuer2WithConfigFiles(preAuthorizedCodeRepository = recordingStore, configureProfilesConfig = { config ->
            val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
            val profile = config.profiles.getValue(id)
            val namespace = profile.credentialData.getValue(ISO_MDL_NAMESPACE).jsonObject
            config.copy(profiles = config.profiles + (id to profile.copy(
                credentialData = JsonObject(profile.credentialData + (
                    ISO_MDL_NAMESPACE to JsonObject(namespace - "birth_date" + ("age_in_years" to JsonPrimitive(36)))
                )),
                idTokenClaimsMapping = mapOf("$.birthdate" to "$.['$ISO_MDL_NAMESPACE'].birth_date"),
                msoData = MsoData(validFrom = AGE_VALID_FROM.toString()),
            )))
        })
        val client = apiClient()
        val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
        val birthDateOverride = CredentialOfferRuntimeOverrides(
            credentialData = buildJsonObject {
                putJsonObject(ISO_MDL_NAMESPACE) { put("birth_date", "1990-08-26") }
            },
        )
        val requests = listOf(
            CredentialOfferCreateRequest(profileId = id, authMethod = AuthenticationMethod.PRE_AUTHORIZED),
            MultiCredentialOfferCreateRequest(
                credentials = listOf(CredentialOfferCredential(id, birthDateOverride), CredentialOfferCredential(id)),
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
            ),
        )
        for (request in requests) {
            val response = client.post("/issuer2/credential-offers") {
                contentType(ContentType.Application.Json)
                when (request) {
                    is CredentialOfferCreateRequest -> setBody(request)
                    is MultiCredentialOfferCreateRequest -> setBody(request)
                }
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue(body.contains("credentialData.$ISO_MDL_NAMESPACE.birth_date"), body)
            assertTrue(body.contains("profile or runtime overrides"), body)
            assertTrue(client.listSessions().isEmpty())
            assertEquals(0, savedCodes)
        }
        val mappedBirthYear = buildJsonObject {
            putJsonObject(ISO_MDL_NAMESPACE) { put("age_birth_year", 1990) }
        }
        for (mapping in listOf(null, mappedBirthYear)) {
            client.assertOfferRejected(
                profileId = id,
                overrides = CredentialOfferRuntimeOverrides(
                    credentialData = buildJsonObject {
                        putJsonObject(ISO_MDL_NAMESPACE) {
                            put("birth_date", "1990-08-26")
                            put("age_birth_year", 1988)
                        }
                    },
                    mapping = mapping,
                ),
                expectedMessage = "credentialData.$ISO_MDL_NAMESPACE.age_birth_year must be 1990",
            )
            assertTrue(client.listSessions().isEmpty())
            assertEquals(0, savedCodes)
        }

        val offer = client.createWalletFlowCredentialOffer(
            scenario = Issuer2CredentialScenarios.isoMdl,
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            txCodeMode = Issuer2TxCodeMode.NONE,
            runtimeOverrides = birthDateOverride,
        )
        assertEquals(1, savedCodes)
        val wallet = Issuer2WalletFlowDriver(client)
        val resolved = wallet.resolve(offer)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null)
        val payload = wallet.requestCredential(resolved, token.access_token, includeDidInProof = false)
        assertSignedBirthDateAndAge(payload)
    }

    @Test
    fun authorizedMdlUsesLoginToPopulateNullBirthDate() = testApplication {
        issueMdlWithLoginClaims(wholeNamespace = false)
    }

    @Test
    fun authorizedMdlUsesLoginToPopulateNullNamespace() = testApplication {
        issueMdlWithLoginClaims(wholeNamespace = true)
    }

    @Test
    fun authorizedMdlRejectsConflictingBirthYearFromLogin() = testApplication {
        issueMdlWithLoginClaims(wholeNamespace = false, conflictingBirthYear = 1988)
    }

    private suspend fun ApplicationTestBuilder.issueMdlWithLoginClaims(
        wholeNamespace: Boolean,
        conflictingBirthYear: Int? = null,
    ) {
        pinIssuanceClock()
        val clientAttestation = createIssuer2ClientAttestationTestMaterial()
        lateinit var loginNamespace: JsonObject
        val idTokenKey = JWKKey.generate(KeyType.secp256r1)
        val oauth = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/authorize") {
                    val request = call.request.queryParameters
                    val callback = URLBuilder(assertNotNull(request["redirect_uri"])).apply {
                        parameters.append("state", assertNotNull(request["state"]))
                        parameters.append("code", "local-login")
                    }
                    call.respondRedirect(callback.buildString())
                }
                post("/token") {
                    assertEquals("local-login", call.receiveParameters()["code"])
                    val claims = buildJsonObject {
                        put("sub", "test-subject")
                        put("birthdate", "1990-08-26")
                        conflictingBirthYear?.let { put("birthyear", it) }
                        put("mdl", loginNamespace)
                    }
                    val idToken = idTokenKey.signJws(claims.toString().encodeToByteArray())
                    call.respondText(
                        buildJsonObject {
                            put("access_token", "local-access-token")
                            put("token_type", "Bearer")
                            put("id_token", idToken)
                        }.toString(),
                        ContentType.Application.Json,
                    )
                }
            }
        }.start(wait = false)
        try {
            val oauthUrl = "http://127.0.0.1:${oauth.engine.resolvedConnectors().single().port}"
            val claimsMapping = if (wholeNamespace) {
                mapOf("$.mdl" to "$.['$ISO_MDL_NAMESPACE']")
            } else {
                buildMap {
                    put("$.birthdate", """$["$ISO_MDL_NAMESPACE"]["birth_date"]""")
                    if (conflictingBirthYear != null) {
                        put("$.birthyear", """$["$ISO_MDL_NAMESPACE"]["age_birth_year"]""")
                    }
                }
            }
            installIssuer2WithConfigFiles(
                configureServiceConfig = { it.copy(clientAuthenticationConfig = clientAttestation.clientAuthenticationConfig) },
                configureAuthenticationConfig = {
                    it.copy(authorizeUrl = "$oauthUrl/authorize", accessTokenUrl = "$oauthUrl/token", clientSecret = "local-test")
                },
                configureProfilesConfig = { config ->
                    val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
                    val profile = config.profiles.getValue(id)
                    val namespace = profile.credentialData.getValue(ISO_MDL_NAMESPACE).jsonObject
                    loginNamespace = JsonObject(
                        namespace.filterKeys { !it.startsWith("age_") } + mapOf(
                            "given_name" to JsonPrimitive("Jane"),
                            "birth_date" to JsonPrimitive("1990-08-26"),
                        ),
                    )
                    val credentialData = if (wholeNamespace) {
                        JsonObject(profile.credentialData + (ISO_MDL_NAMESPACE to JsonNull))
                    } else {
                        val pendingBirthDate = if (conflictingBirthYear == null) {
                            namespace + mapOf(
                                "birth_date" to JsonNull,
                                "age_in_years" to JsonPrimitive(36),
                                "age_birth_year" to JsonPrimitive(1990),
                            )
                        } else {
                            namespace.filterKeys { !it.startsWith("age_") } + ("birth_date" to JsonNull)
                        }
                        JsonObject(profile.credentialData + (ISO_MDL_NAMESPACE to JsonObject(pendingBirthDate)))
                    }
                    config.copy(profiles = config.profiles + (id to profile.copy(
                        credentialData = credentialData,
                        idTokenClaimsMapping = claimsMapping,
                        msoData = MsoData(validFrom = AGE_VALID_FROM.toString()),
                    )))
                },
            )
            val client = apiClient()
            val scenario = Issuer2CredentialScenarios.isoMdl
            val walletConfig = ClientConfiguration(
                clientId = "issuer2-wallet-test",
                redirectUris = listOf("https://wallet.example/callback"),
            )
            val wallet = Issuer2WalletFlowDriver(client, walletConfig, clientAttestation.attestationAssembler)
            val offer = client.createWalletFlowCredentialOffer(
                scenario = scenario,
                authenticationMethod = AuthenticationMethod.AUTHORIZED,
                issuerStateMode = IssuerStateMode.INCLUDE,
            )
            val issuance = client.getSession(offer.offerId).issuanceRequests.single()
            assertEquals(claimsMapping, issuance.idTokenClaimsMapping)
            if (wholeNamespace) {
                assertEquals(JsonNull, issuance.credentialData[ISO_MDL_NAMESPACE])
            } else {
                assertEquals(JsonNull, issuance.credentialData.getValue(ISO_MDL_NAMESPACE).jsonObject["birth_date"])
            }
            val resolved = wallet.resolve(offer)
            val login = wallet.startAuthorizationCodeFlowWithIssuerState(offer, resolved, scenario)
            val providerUrl = client.get(login).redirectLocation()
            val callback = HttpClient { followRedirects = false }.use { provider ->
                provider.get(providerUrl).redirectLocation()
            }
            val walletRedirect = client.get(callback).redirectLocation()
            val code = assertNotNull(Url(walletRedirect).parameters["code"], walletRedirect)
            val token = wallet.exchangeAuthorizationCode(resolved, code)
            if (conflictingBirthYear == null) {
                val credential = wallet.requestCredential(resolved, token.access_token, includeDidInProof = false)
                assertSignedBirthDateAndAge(credential, age = if (wholeNamespace) null else 36)
            } else {
                val mapped = client.getSession(offer.offerId).issuanceRequests.single()
                    .credentialData.getValue(ISO_MDL_NAMESPACE).jsonObject
                assertEquals(JsonPrimitive("1990-08-26"), mapped["birth_date"])
                assertEquals(JsonPrimitive(conflictingBirthYear), mapped["age_birth_year"])
                assertTrue("age_in_years" !in mapped)
                val configurationId = scenario.credentialConfigurationId
                val proofs = wallet.buildJwtProofs(
                    resolved.issuerMetadata, configurationId, includeDidInProof = false, clientId = walletConfig.clientId,
                )
                val response = client.post(resolved.issuerMetadata.credentialEndpoint) {
                    bearerAuth(token.access_token)
                    contentType(ContentType.Application.Json)
                    setBody(credentialRequest(configurationId, proofs))
                }
                val error = response.bodyAsText()
                assertEquals(HttpStatusCode.InternalServerError, response.status, error)
                assertTrue(error.contains("server_error"), error)
            }
        } finally {
            oauth.stop(500, 500)
        }
    }

    private fun ApplicationTestBuilder.pinIssuanceClock(now: Instant = AGE_VALID_FROM - 1.days) {
        application {
            intercept(ApplicationCallPipeline.Plugins) {
                withContext(IssuanceClock(InstantClock(now))) { proceed() }
            }
        }
    }

    private suspend fun HttpResponse.redirectLocation(): String {
        assertEquals(HttpStatusCode.Found, status, bodyAsText())
        return assertNotNull(headers[HttpHeaders.Location])
    }

    @OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)
    private fun assertSignedBirthDateAndAge(
        payload: JsonObject,
        age: Int? = 36,
        expectedValidFrom: Instant = AGE_VALID_FROM,
    ) {
        assertEquals(expectedValidFrom, mdocValidityInfo(payload).validFrom)
        val claims = assertNotNull(decodeIssuerSigned(payload).namespaces?.get(ISO_MDL_NAMESPACE))
            .entries.associate { it.value.elementIdentifier to it.value.elementValue }
        val missing = setOf(
            "family_name", "given_name", "birth_date", "issue_date", "expiry_date", "issuing_country",
            "issuing_authority", "document_number", "portrait", "driving_privileges", "un_distinguishing_sign",
        ) - claims.keys
        assertTrue(missing.isEmpty(), "Missing mandatory mDL elements: $missing")
        assertEquals(CborString("1990-08-26", 1004uL), claims["birth_date"])
        assertEquals(age?.let { CborInteger(it.toLong()) }, claims["age_in_years"])
        if (age == null) {
            assertEquals(CborString("Jane"), claims["given_name"])
            assertTrue(claims.keys.none { it.startsWith("age_") })
        } else {
            assertEquals(CborInteger(1990), claims["age_birth_year"])
        }
    }

    @Test
    fun msoTimestampsRoundIndependentlyOfCredentialDataFunctions() = testApplication {
        val claimTime = SAMPLE_ISSUANCE
        val recordedSigned = Instant.parse("2026-12-27T12:00:00Z")
        val explicitStart = Instant.parse("2026-12-27T13:00:00Z")
        val expectedUpdate = recordedSigned + 1.days
        pinIssuanceClock(claimTime)
        installIssuer2WithConfigFiles(configureProfilesConfig = { config ->
            val id = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
            val profile = config.profiles.getValue(id).copy(
                msoData = MsoData(validUntil = "<timestamp-in:365d>", expectedUpdate = "<timestamp-in:1d>"),
            )
            config.copy(profiles = config.profiles + (id to profile))
        })
        val client = apiClient()
        val mapping = buildJsonObject {
            putJsonObject(ISO_MDL_NAMESPACE) {
                put("birth_date", "<date-before:13272d>")
            }
        }
        val data = buildJsonObject {
            putJsonObject(ISO_MDL_NAMESPACE) { put("age_in_years", 36) }
        }
        val variants = listOf(
            Triple(MsoData(), recordedSigned, expectedUpdate),
            Triple(MsoData(validFrom = "<timestamp>"), recordedSigned, expectedUpdate),
            Triple(MsoData(validFrom = explicitStart.toString(), expectedUpdateCleared = true), explicitStart, null),
        )
        for ((override, expectedStart, expectedHint) in variants) {
            val payload = client.issueMdocCredential(
                CredentialOfferRuntimeOverrides(credentialData = data, mapping = mapping, msoData = override),
            )
            val validity = mdocValidityInfo(payload)
            assertEquals(recordedSigned, validity.signed)
            assertEquals(recordedSigned + 365.days, validity.validUntil)
            assertEquals(expectedHint, validity.expectedUpdate)
            assertSignedBirthDateAndAge(payload, expectedValidFrom = expectedStart)
        }
    }

    @Test
    fun issuedMdocRoundsConfiguredProfileMsoData() = testApplication {
        val now = SAMPLE_ISSUANCE
        pinIssuanceClock(now)
        val validity = issueIsoMdl()
        assertTrue(validity.validFrom - now in (-2.days..2.days))
        assertEquals(validity.signed, validity.validFrom)
        assertTwelveHourUtcBoundary(validity.validUntil)
        assertTrue(validity.validUntil - validity.validFrom in (364.days..366.days))
        val expectedUpdate = assertNotNull(validity.expectedUpdate)
        assertTwelveHourUtcBoundary(expectedUpdate)
        assertTrue(expectedUpdate - validity.validFrom in (179.days..181.days))
    }

    @Test
    fun offerJsonNullExpectedUpdateClearsProfileValue() = testApplication {
        pinIssuanceClock(SAMPLE_ISSUANCE)
        val validity = issueIsoMdl(
            runtimeOverrides = CredentialOfferRuntimeOverrides(
                msoData = MsoData(expectedUpdateCleared = true),
            ),
            configureProfiles = withIsoMdlMsoData(),
        )
        assertNull(validity.expectedUpdate)
        assertTrue(validity.validUntil - validity.validFrom in (364.days..366.days))
    }

    @Test
    fun offerlessScopeSessionCopiesProfileMsoData() = testApplication {
        assertOfferlessSessionCopiesProfileMsoData(Issuer2AuthorizationRequestMode.SCOPE)
    }

    @Test
    fun offerlessAuthorizationDetailsSessionCopiesProfileMsoData() = testApplication {
        assertOfferlessSessionCopiesProfileMsoData(Issuer2AuthorizationRequestMode.AUTHORIZATION_DETAILS)
    }

    @Test
    fun authorizationCodeOfferWithIssuerStateKeepsOfferMsoData() = testApplication {
        pinIssuanceClock(SAMPLE_ISSUANCE)
        val scenario = Issuer2CredentialScenarios.isoMdl
        val offerMsoData = MsoData(validUntil = "<timestamp-in:240d>")
        installIssuer2WithConfigFiles(configureProfilesConfig = withIsoMdlMsoData())
        val client = apiClient()
        val walletFlow = Issuer2WalletFlowDriver(client)
        val createdOffer = client.createWalletFlowCredentialOffer(
            scenario = scenario,
            authenticationMethod = AuthenticationMethod.AUTHORIZED,
            issuerStateMode = IssuerStateMode.INCLUDE,
            runtimeOverrides = CredentialOfferRuntimeOverrides(msoData = offerMsoData),
        )
        walletFlow.startAuthorizationCodeFlowWithIssuerState(
            createdOffer = createdOffer,
            resolvedOffer = walletFlow.resolve(createdOffer),
            scenario = scenario,
        )
        assertEquals(
            PROFILE_MSO_DATA.copy(validUntil = offerMsoData.validUntil),
            client.getSession(createdOffer.offerId).issuanceRequests.single().msoData,
        )
    }

    @Test
    fun authorizationCodeOfferWithoutIssuerStateCopiesProfileMsoData() = testApplication {
        pinIssuanceClock(SAMPLE_ISSUANCE)
        val scenario = Issuer2CredentialScenarios.isoMdl
        installIssuer2WithConfigFiles(configureProfilesConfig = withIsoMdlMsoData())
        val client = apiClient()
        val walletFlow = Issuer2WalletFlowDriver(client)
        val createdOffer = client.createWalletFlowCredentialOffer(
            scenario = scenario,
            authenticationMethod = AuthenticationMethod.AUTHORIZED,
            issuerStateMode = IssuerStateMode.OMIT,
        )
        walletFlow.startAuthorizationCodeFlowWithoutIssuerState(
            resolvedOffer = walletFlow.resolve(createdOffer),
            scenario = scenario,
        )
        val authorizationSession = client.listSessions().single { session ->
            session.issuanceRequests.single().profileId == scenario.profileId && session.sessionId != createdOffer.offerId
        }
        assertNotEquals(createdOffer.offerId, authorizationSession.sessionId)
        assertEquals(PROFILE_MSO_DATA, authorizationSession.issuanceRequests.single().msoData)
    }

    private suspend fun ApplicationTestBuilder.assertOfferlessSessionCopiesProfileMsoData(
        requestMode: Issuer2AuthorizationRequestMode,
    ) {
        val scenario = Issuer2CredentialScenarios.isoMdl
        installIssuer2WithConfigFiles(configureProfilesConfig = withIsoMdlMsoData())
        val client = apiClient()
        Issuer2WalletFlowDriver(client).startOfferlessAuthorizationCodeFlow(scenario, requestMode)
        val session = client.listSessions().single { it.issuanceRequests.single().profileId == scenario.profileId }
        assertEquals(PROFILE_MSO_DATA, session.issuanceRequests.single().msoData)
    }

    private suspend fun ApplicationTestBuilder.issueIsoMdl(
        runtimeOverrides: CredentialOfferRuntimeOverrides? = null,
        configureProfiles: (Issuer2ProfilesConfig) -> Issuer2ProfilesConfig = { it },
    ): ValidityInfo = mdocValidityInfo(issueIsoMdlCredential(runtimeOverrides, configureProfiles))

    private suspend fun ApplicationTestBuilder.issueIsoMdlCredential(
        runtimeOverrides: CredentialOfferRuntimeOverrides? = null,
        configureProfiles: (Issuer2ProfilesConfig) -> Issuer2ProfilesConfig = { it },
    ): JsonObject {
        installIssuer2WithConfigFiles(configureProfilesConfig = configureProfiles)
        return apiClient().issueMdocCredential(runtimeOverrides)
    }

    private suspend fun HttpClient.assertOfferRejected(
        profileId: String,
        overrides: CredentialOfferRuntimeOverrides,
        expectedMessage: String,
    ): String {
        val response = post("/issuer2/credential-offers") {
            contentType(ContentType.Application.Json)
            setBody(CredentialOfferCreateRequest(
                profileId = profileId,
                authMethod = AuthenticationMethod.PRE_AUTHORIZED,
                runtimeOverrides = overrides,
            ))
        }
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.BadRequest, response.status, body)
        assertTrue(expectedMessage in body, body)
        return body
    }

    private suspend fun HttpClient.issueMdocCredential(
        runtimeOverrides: CredentialOfferRuntimeOverrides?,
        scenario: Issuer2CredentialScenario = Issuer2CredentialScenarios.isoMdl,
    ): JsonObject {
        val client = this
        val walletFlow = Issuer2WalletFlowDriver(client)

        val createdOffer = client.createWalletFlowCredentialOffer(
            scenario = scenario,
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            txCodeMode = Issuer2TxCodeMode.NONE,
            runtimeOverrides = runtimeOverrides,
        )
        assertSessionStatus(client, createdOffer.offerId, "ACTIVE")

        val resolvedOffer = walletFlow.resolve(createdOffer)
        val tokenResponse = walletFlow.exchangePreAuthorizedCode(resolvedOffer, txCode = null)
        assertBearerAccessToken(tokenResponse)
        assertRefreshToken(tokenResponse)

        val credentialPayload = walletFlow.requestCredential(
            resolvedOffer = resolvedOffer,
            accessToken = tokenResponse.access_token,
            includeDidInProof = false,
        )
        if (scenario == Issuer2CredentialScenarios.isoMdl) assertIsoMdlCredentialPayload(credentialPayload)
        assertSessionStatus(client, createdOffer.offerId, "SUCCESSFUL")
        return credentialPayload
    }

    private fun mdocNamespaceJson(credentialPayload: JsonObject, namespace: String): JsonObject =
        decodeIssuerSigned(credentialPayload).namespacesToJson().getValue(namespace).jsonObject

    @OptIn(ExperimentalSerializationApi::class)
    private fun decodeIssuerSigned(credentialPayload: JsonObject): IssuerSigned {
        val issuedCredentialBytes = credentialPayload.getValue("credentials")
            .let { it as JsonArray }
            .single()
            .jsonObject
            .getValue("credential")
            .jsonPrimitive
            .content
            .decodeFromBase64Url()
        return coseCompliantCbor.decodeFromByteArray<IssuerSigned>(issuedCredentialBytes)
    }

    private fun withIsoMdlMsoData(): (Issuer2ProfilesConfig) -> Issuer2ProfilesConfig = { config ->
        val isoMdl = config.profiles.getValue(Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID)
        config.copy(
            profiles = config.profiles + (Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID to isoMdl.copy(msoData = PROFILE_MSO_DATA)),
        )
    }

    private companion object {
        const val ISO_MDL_NAMESPACE = "org.iso.18013.5.1"
        val SAMPLE_ISSUANCE = Instant.parse("2026-12-27T14:00:00Z")
        val AGE_VALID_FROM = Instant.parse("2027-08-25T00:00:00Z")
        val PROFILE_MSO_DATA = MsoData(
            validFrom = "<timestamp>",
            validUntil = "<timestamp-in:365d>",
            expectedUpdate = "<timestamp-in:180d>",
        )

        private fun assertTwelveHourUtcBoundary(instant: kotlin.time.Instant) {
            val text = instant.toString()
            assertTrue(
                text.endsWith("T00:00:00Z") || text.endsWith("T12:00:00Z"),
                "expected 12-hour UTC bucket, got $text",
            )
        }
    }
}
