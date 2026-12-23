package id.walt.issuer2.openid4vci

import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.commons.config.ConfigManager
import id.walt.commons.config.WaltConfig
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.web.modules.AuthenticationServiceModule
import id.walt.commons.web.plugins.configureStatusPages
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.utils.JwsUtils.decodeJws
import id.walt.issuer2.config.AuthenticationServiceConfig
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.openid4vci.metadata.issuer.signing.SignedMetadataConfig
import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningMethod
import id.walt.openid4vci.metadata.issuer.signing.ResolvedMetadataSigningKey
import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningKeyReferenceResolver
import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningCertificateReferenceResolver
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.Signer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.issuer2.config.registerIssuer2ConfigDecoders
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.configurePlugins
import id.walt.issuer2.controller.Issuer2RouteSurface
import id.walt.issuer2.issuer2Module
import id.walt.issuer2.testsupport.Issuer2CredentialScenarios
import id.walt.issuer2.testsupport.MetadataCertificateFixture
import id.walt.issuer2.testsupport.Issuer2WalletFlowDriver
import id.walt.issuer2.testsupport.createCredentialOffer
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.web.plugins.issuer2AuthenticationPluginAmendment
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.CryptographicBindingMethod
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.clientauth.attestation.ClientAttestationSigningAlgorithms
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadataJwt
import id.walt.openid4vci.metadata.issuer.SigningAlgId
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.proofs.ProofType
import id.walt.openid4vci.metadata.issuer.KeyAttestationsRequired
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import id.walt.openid4vci.tokens.jwt.JwtHeaderParams
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.sdjwt.metadata.issuer.JWTVCIssuerMetadata
import id.walt.sdjwt.metadata.type.SdJwtVcTypeMetadataDraft04
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.getSplitValues
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.KClass
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFails
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

class Issuer2MetadataEndpointTest {
    @TempDir
    lateinit var temporaryDirectory: Path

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
    fun bundledDockerPaymentMetadataMatchesTheServiceCatalogue() {
        loadIssuer2ConfigFiles()
        val servicePayment = ConfigManager.getConfig<Issuer2MetadataConfig>()
            .sdJwtVcTypeMetadataConfiguration.getValue("sca_payment_card_sd_jwt")
        val dockerMetadata = issuer2ConfigDir().parent.parent.parent
            .resolve("docker-compose/issuer-api2/config/credential-issuer-metadata.conf")
        loadIssuer2ConfigFiles(metadataConfigFile = dockerMetadata)
        val dockerPayment = ConfigManager.getConfig<Issuer2MetadataConfig>()
            .sdJwtVcTypeMetadataConfiguration.getValue("sca_payment_card_sd_jwt")
        assertEquals(servicePayment, dockerPayment, "Docker and service deployments must publish the same payment instructions")
    }

    @Test
    fun claimPathIntegersBeyondInt64ArePublishedExactly() = testApplication {
        val metadataConfig = Files.createTempFile(temporaryDirectory, "credential-issuer-metadata-", ".conf")
        Files.writeString(
            metadataConfig,
            Files.readString(issuer2ConfigDir().resolve("credential-issuer-metadata.conf")) + """
                |credentialConfigurations.sca_payment_card_mso_mdoc.credential_metadata.claims += {
                |  path = ["eu.europa.ec.eudi.sca.payment_card.1", "limits", 10000000000000000001]
                |}
                |credentialConfigurations.sca_payment_card_mso_mdoc.credential_metadata.claims += {
                |  path = ["eu.europa.ec.eudi.sca.payment_card.1", "limits", "10000000000000000001"]
                |}
                |""".trimMargin(),
        )
        installIssuer2WithConfigFiles(metadataConfigFile = metadataConfig)

        val response = apiClient().get("/.well-known/openid-credential-issuer/openid4vci")
        assertEquals(HttpStatusCode.OK, response.status)
        val paths = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            .getValue("credential_configurations_supported").jsonObject
            .getValue("sca_payment_card_mso_mdoc").jsonObject
            .getValue("credential_metadata").jsonObject
            .getValue("claims").jsonArray
            .map { it.jsonObject.getValue("path").toString() }

        assertTrue("""["eu.europa.ec.eudi.sca.payment_card.1","limits",10000000000000000001]""" in paths, paths.toString())
        assertTrue("""["eu.europa.ec.eudi.sca.payment_card.1","limits","10000000000000000001"]""" in paths, paths.toString())
    }

    @Test
    fun unknownVctTypesReturnNotFoundThroughBothMetadataUrls() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        listOf("/.well-known/vct/missing-type", "$OPENID4VCI_PREFIX/missing-type").forEach { path ->
            assertEquals(HttpStatusCode.NotFound, client.get(path).status, path)
        }
    }

    @Test
    fun restrictedIssuerDoesNotTreatProtocolPathsAsVctTypes() = testApplication {
        installIssuer2WithConfigFiles(Issuer2RouteSurface.preAuthorizedCodeOnly)
        val client = apiClient()
        val disabledPaths = listOf(
            "authorize", "credential-offer?id=any-session", "par", "token", "nonce", "credential",
            "external_login", "external_login/request", "external", "external/oauth/callback", "%61uthorize",
        )
        // Collect all responses before asserting so a failure does not hide a second route collision.
        val statuses = disabledPaths.associateWith { client.get("$OPENID4VCI_PREFIX/$it").status }
        assertEquals(disabledPaths.associateWith { HttpStatusCode.NotFound }, statuses)
        assertEquals(HttpStatusCode.NotFound, client.post("$OPENID4VCI_PREFIX/par").status)
        (disabledPaths.take(6) + listOf("jwks", "external_login", "external")).forEach { name ->
            assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/vct/$name").status, name)
        }
        assertEquals(HttpStatusCode.OK, client.get("$OPENID4VCI_PREFIX/jwks").status)
        val metadata = client.get("/.well-known/openid-credential-issuer/openid4vci").body<CredentialIssuerMetadata>()
        assertSelfHostedSdJwtVcTypeMetadata(client, metadata)
    }

    @Test
    fun fullIssuerStillEvaluatesAuthorizationRequests() = testApplication {
        installIssuer2WithConfigFiles()
        val response = apiClient().get("$OPENID4VCI_PREFIX/authorize")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("client_id"), "Expected validation of the missing OAuth client_id")
    }

    @Test
    fun shouldHaveValidMetadataEndpointsFromConfigFiles() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()

        val credentialIssuerMetadataRaw = client.get("/.well-known/openid-credential-issuer/openid4vci")
        assertEquals(HttpStatusCode.OK, credentialIssuerMetadataRaw.status)
        val credentialIssuerMetadata = credentialIssuerMetadataRaw.body<CredentialIssuerMetadata>()

        val authorizationServerMetadataRaw = client.get("/.well-known/oauth-authorization-server/openid4vci")
        assertEquals(HttpStatusCode.OK, authorizationServerMetadataRaw.status)
        assertEquals(ContentType.Application.Json, authorizationServerMetadataRaw.contentType()?.withoutParameters())
        val authorizationServerMetadata = authorizationServerMetadataRaw.body<AuthorizationServerMetadata>()
        assertNull(authorizationServerMetadata.signedMetadata)
        val authorizationServerMetadataJson = client
            .get("/.well-known/oauth-authorization-server/openid4vci")
            .body<JsonObject>()

        assertFalse("signed_metadata" in authorizationServerMetadataJson)
        val jwtVcIssuerMetadataRaw = client.get("/.well-known/jwt-vc-issuer/openid4vci")
        assertEquals(HttpStatusCode.OK, jwtVcIssuerMetadataRaw.status)
        val jwtVcIssuerMetadata = jwtVcIssuerMetadataRaw.body<JWTVCIssuerMetadata>()

        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/.well-known/openid-credential-issuer/openid4vci").status)
        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/.well-known/oauth-authorization-server/openid4vci").status)
        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/.well-known/jwt-vc-issuer/openid4vci").status)
        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/.well-known/vct/$SD_JWT_INTERNAL_CONFIG_ID").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/openid-credential-issuer").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/oauth-authorization-server").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/jwt-vc-issuer").status)
        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/.well-known/vct").status)

        assertNull(credentialIssuerMetadata.authorizationServers)
        assertEquals(ISSUER_BASE_URL, credentialIssuerMetadata.credentialIssuer)
        assertEquals("$ISSUER_BASE_URL/credential", credentialIssuerMetadata.credentialEndpoint)
        assertEquals("$ISSUER_BASE_URL/nonce", credentialIssuerMetadata.nonceEndpoint)
        assertEquals(setOf("en-US", "de-DE"), credentialIssuerMetadata.display?.mapNotNull { it.locale }?.toSet())

        assertEquals(ISSUER_BASE_URL, authorizationServerMetadata.issuer)
        assertEquals("$ISSUER_BASE_URL/authorize", authorizationServerMetadata.authorizationEndpoint)
        assertEquals("$ISSUER_BASE_URL/token", authorizationServerMetadata.tokenEndpoint)
        assertEquals("$ISSUER_BASE_URL/jwks", authorizationServerMetadata.jwksUri)
        assertEquals("$ISSUER_BASE_URL/par", authorizationServerMetadata.pushedAuthorizationRequestEndpoint)
        assertEquals(false, authorizationServerMetadata.requirePushedAuthorizationRequests)
        assertEquals(true, authorizationServerMetadata.authorizationResponseIssParameterSupported)
        assertEquals(
            true,
            authorizationServerMetadataJson["authorization_response_iss_parameter_supported"]
                ?.jsonPrimitive
                ?.booleanOrNull,
        )
        assertEquals(listOf("S256"), authorizationServerMetadata.codeChallengeMethodsSupported)
        assertEquals(setOf("attest_jwt_client_auth"), authorizationServerMetadata.tokenEndpointAuthMethodsSupported)
        assertNull(authorizationServerMetadata.tokenEndpointAuthSigningAlgValuesSupported)
        assertEquals(
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
            authorizationServerMetadata.clientAttestationSigningAlgValuesSupported,
        )
        assertEquals(
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
            authorizationServerMetadata.clientAttestationPopSigningAlgValuesSupported,
        )
        assertEquals(setOf("ES256"), authorizationServerMetadata.dpopSigningAlgValuesSupported)
        assertEquals(true, authorizationServerMetadata.preAuthorizedGrantAnonymousAccessSupported)
        assertEquals(
            setOf(
                GrantType.AuthorizationCode.value,
                GrantType.PreAuthorizedCode.value,
                GrantType.RefreshToken.value,
            ),
            authorizationServerMetadata.grantTypesSupported,
        )
        assertEquals(
            listOf("S256"),
            authorizationServerMetadataJson["code_challenge_methods_supported"]
                ?.jsonArray
                ?.map { it.jsonPrimitive.content },
        )

        assertEquals(ISSUER_BASE_URL, jwtVcIssuerMetadata.issuer)
        assertEquals("$ISSUER_BASE_URL/jwks", jwtVcIssuerMetadata.jwksUri)
        assertNull(jwtVcIssuerMetadata.jwks)

        assertJwtVcJsonConfiguration(credentialIssuerMetadata)
        assertMdocConfiguration(credentialIssuerMetadata)
        assertSdJwtVcConfiguration(credentialIssuerMetadata)
        assertCredentialEncryptionMetadata(credentialIssuerMetadata)
        assertConfiguredCredentialScenariosAreAdvertised(credentialIssuerMetadata)
        assertSdJwtCatalogConfigurations(credentialIssuerMetadata)
        assertCredentialCardDisplayMetadata(credentialIssuerMetadata)
        assertCredentialClaimsMetadata(credentialIssuerMetadata)
        assertSelfHostedSdJwtVcTypeMetadata(client, credentialIssuerMetadata)
        assertCredentialCardArtIsServed(client)
    }

    @Test
    fun shouldServeSignedCredentialIssuerMetadataForBothRegisteredMediaTypes() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()
        val metadataPath = "/.well-known/openid-credential-issuer/openid4vci"
        val unsignedMetadata = client.get(metadataPath) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }.body<JsonObject>()
        assertFalse("issuer_info" in unsignedMetadata)
        val signingKey = KeyManager
            .resolveSerializedKey(ConfigManager.getConfig<Issuer2ServiceConfig>().ciTokenKey)
            .getPublicKey()

        listOf(
            CredentialIssuerMetadataJwt.MEDIA_TYPE,
            CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE,
        ).forEach { mediaType ->
            val response = client.get(metadataPath) {
                header(HttpHeaders.Accept, mediaType)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                ContentType.parse(mediaType),
                response.contentType()?.withoutParameters(),
            )
            assertTrue(HttpHeaders.Accept in response.headers.getSplitValues(HttpHeaders.Vary).orEmpty())

            val compactJws = response.bodyAsText()
            val decoded = compactJws.decodeJws()
            assertEquals(signingKey.keyType.jwsAlg, decoded.header[JwtHeaderParams.ALGORITHM]?.jsonPrimitive?.content)
            assertEquals(CredentialIssuerMetadataJwt.TYPE, decoded.header[JwtHeaderParams.TYPE]?.jsonPrimitive?.content)
            assertEquals(signingKey.getKeyId(), decoded.header[JwtHeaderParams.KEY_ID]?.jsonPrimitive?.content)
            val publicJwk = assertNotNull(decoded.header[JwtHeaderParams.JSON_WEB_KEY]?.jsonObject)
            assertEquals(signingKey.getKeyId(), publicJwk["kid"]?.jsonPrimitive?.content)
            assertEquals(signingKey.keyType.jwsAlg, publicJwk["alg"]?.jsonPrimitive?.content)
            assertEquals("sig", publicJwk["use"]?.jsonPrimitive?.content)
            assertFalse("d" in publicJwk)
            assertEquals(ISSUER_BASE_URL, decoded.payload[JwtPayloadClaims.ISSUER]?.jsonPrimitive?.content)
            assertEquals(ISSUER_BASE_URL, decoded.payload[JwtPayloadClaims.SUBJECT]?.jsonPrimitive?.content)
            assertNotNull(decoded.payload[JwtPayloadClaims.ISSUED_AT]?.jsonPrimitive?.content?.toLongOrNull())
            assertFalse(JwtPayloadClaims.EXPIRATION in decoded.payload)
            unsignedMetadata.forEach { (name, value) ->
                assertEquals(value, decoded.payload[name], "Signed payload must preserve metadata parameter $name")
            }
            assertTrue(signingKey.verifyJws(compactJws).isSuccess)
        }
    }

    @Test
    fun rejectsInvalidRegistrationThroughConfigLoader() {
        val file = temporaryDirectory.resolve("credential-issuer-metadata.conf")
        Files.writeString(file, """issuerRegistrationCertificate = "invalid" """)
        val id = "credential-issuer-metadata"
        System.setProperty("config.file.$id", file.toString())
        registerIssuer2ConfigDecoders()
        val result = ConfigManager.loadConfig(ConfigManager.ConfigData(id, Issuer2MetadataConfig::class), emptyArray())
        val error = assertNotNull(result.exceptionOrNull())
        assertTrue(error.stackTraceToString().contains("issuerRegistrationCertificate"))
    }

    @Test
    fun certificateMetadataPreservesPayloadNegotiationAndTokenSigning() = testApplication {
        val fixture = MetadataCertificateFixture(leafUsage = KeyUsage.nonRepudiation, leafSubject = "CN=Metadata,2.5.4.97=DE-123")
        val registrar = MetadataCertificateFixture(leafSubject = "CN=Test registrar")
        val chain = Json.encodeToString(registrar.chain.map { Base64.getEncoder().encodeToString(it.encoded) })
        val header = """{"alg":"ES256","typ":"rc-wrp+jwt","x5c":$chain}"""
        val claims = """{"iat":1767225600,"sub":"DE-123","name":"Metadata","entitlements":["https://uri.etsi.org/19475/Entitlement/Non_Q_EAA_Provider"],
            "provides_attestations":[{"format":"mso_mdoc","meta":{"doctype_value":"org.iso.18013.5.1.mDL"}}]}"""
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val input = listOf(header, claims).joinToString(".") { encoder.encodeToString(it.encodeToByteArray()) }
        val signature = java.security.Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(registrar.keyPair.private)
            update(input.encodeToByteArray())
            sign()
        }
        val certificate = "$input.${encoder.encodeToString(signature)}"
        val metadataFile = temporaryDirectory.resolve("credential-issuer-metadata.conf")
        Files.writeString(metadataFile, Files.readString(issuer2ConfigDir().resolve("credential-issuer-metadata.conf")) +
                "\nissuerRegistrationCertificate = \"$certificate\"\n")
        installIssuer2WithConfigFiles(signedMetadata = fixture.config(), metadataConfigFile = metadataFile)
        val client = apiClient()
        val path = "/.well-known/openid-credential-issuer/openid4vci"
        val unsignedResponse = client.get(path) { header(HttpHeaders.Accept, "application/json") }
        assertEquals(ContentType.Application.Json, unsignedResponse.contentType()?.withoutParameters())
        assertTrue(HttpHeaders.Accept in unsignedResponse.headers.getSplitValues(HttpHeaders.Vary).orEmpty())
        val unsigned = unsignedResponse.body<JsonObject>()
        assertEquals(Json.parseToJsonElement("""[{"format":"registration_cert","data":"$certificate"}]"""), unsigned["issuer_info"])
        val published = unsigned.getValue("issuer_info").jsonArray.single().jsonObject.getValue("data").jsonPrimitive.content
        assertTrue(MetadataCertificateFixture.verifies(published, registrar.leaf))
        val tokenKey = KeyManager.resolveSerializedKey(ConfigManager.getConfig<Issuer2ServiceConfig>().ciTokenKey).getPublicKey()
        val oauthJwt = client.assertSignedAuthorizationServerMetadata()
        assertFalse("issuer_info" in oauthJwt.decodeJws().payload)
        assertTrue(MetadataCertificateFixture.verifies(oauthJwt, fixture.leaf))
        assertTrue(tokenKey.verifyJws(oauthJwt).isFailure)
        assertNull(oauthJwt.decodeJws().header["jwk"])
        assertEquals(fixture.chain.map { Base64.getEncoder().encodeToString(it.encoded) },
            oauthJwt.decodeJws().header.getValue("x5c").jsonArray.map { it.jsonPrimitive.content })
        val acceptCases = listOf(
            "application/jwt" to "application/jwt",
            CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE to CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE,
            "application/json;q=0.5, application/jwt;q=1" to "application/jwt",
        )
        for ((accept, expectedContentType) in acceptCases) {
            val response = client.get(path) { header(HttpHeaders.Accept, accept) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.parse(expectedContentType), response.contentType()?.withoutParameters())
            assertTrue(HttpHeaders.Accept in response.headers.getSplitValues(HttpHeaders.Vary).orEmpty())
            val jwt = response.bodyAsText()
            assertEquals(3, jwt.split('.').size)
            assertFalse(jwt.startsWith('"'))
            assertTrue(MetadataCertificateFixture.verifies(jwt, fixture.leaf))
            assertTrue(tokenKey.verifyJws(jwt).isFailure)
            val decoded = jwt.decodeJws()
            assertEquals("ES256", decoded.header["alg"]?.jsonPrimitive?.content)
            assertEquals(CredentialIssuerMetadataJwt.TYPE, decoded.header["typ"]?.jsonPrimitive?.content)
            assertNull(decoded.header["jwk"])
            assertTrue(decoded.header["kid"]?.jsonPrimitive?.content != tokenKey.getKeyId())
            assertEquals(fixture.chain.map { Base64.getEncoder().encodeToString(it.encoded) },
                decoded.header["x5c"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(ISSUER_BASE_URL, decoded.payload["iss"]?.jsonPrimitive?.content)
            assertEquals(ISSUER_BASE_URL, decoded.payload["sub"]?.jsonPrimitive?.content)
            val issuedAt = assertNotNull(decoded.payload["iat"]?.jsonPrimitive?.content?.toLongOrNull())
            assertTrue(kotlin.math.abs(java.time.Instant.now().epochSecond - issuedAt) < 60)
            assertEquals(unsigned, JsonObject(decoded.payload.filterKeys { it !in setOf("iss", "sub", "iat") }))
            assertFalse(decoded.header.toString().contains("PRIVATE KEY"))
            assertFalse(decoded.payload.toString().contains("PRIVATE KEY"))
        }
        val preferredJson = client.get(path) { header(HttpHeaders.Accept, "application/json;q=1, application/jwt;q=0.5") }
        assertEquals(unsigned, preferredJson.body<JsonObject>())

        val wallet = Issuer2WalletFlowDriver(client)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_PRE_AUTHORIZED_OFFER_BY_REFERENCE.copy(profileId = "isoMdl"))
        val resolved = wallet.resolve(offer)
        assertEquals(ISSUER_BASE_URL, resolved.offer.credentialIssuer)
        val token = wallet.exchangePreAuthorizedCode(resolved, txCode = null).access_token
        assertTrue(tokenKey.verifyJws(token).isSuccess)
        assertFalse(MetadataCertificateFixture.verifies(token, fixture.leaf))
        assertEquals(tokenKey.getKeyId(), token.decodeJws().header["kid"]?.jsonPrimitive?.content)
    }

    @Test
    fun dedicatedJwkMetadataPreservesPayloadAndTokenKey() = testApplication {
        val key = JWKKey.generate(KeyType.secp256r1)
        val jwk = JsonObject(key.exportJWKObject() + ("kid" to JsonPrimitive("dedicated-metadata")))
        val config = MetadataSigningMethod.StaticJwk(jwk)
        installIssuer2WithConfigFiles(signedMetadata = config)
        val client = apiClient()
        val path = "/.well-known/openid-credential-issuer/openid4vci"
        val unsigned = client.get(path).body<JsonObject>()
        val tokenKey = KeyManager.resolveSerializedKey(ConfigManager.getConfig<Issuer2ServiceConfig>().ciTokenKey).getPublicKey()
        for (mediaType in listOf(CredentialIssuerMetadataJwt.MEDIA_TYPE, CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE)) {
            val response = client.get(path) { header(HttpHeaders.Accept, mediaType) }
            assertEquals(ContentType.parse(mediaType), response.contentType()?.withoutParameters())
            assertTrue(HttpHeaders.Accept in response.headers.getSplitValues(HttpHeaders.Vary).orEmpty())
            val jwt = response.bodyAsText()
            assertTrue(key.getPublicKey().verifyJws(jwt).isSuccess)
            assertTrue(tokenKey.verifyJws(jwt).isFailure)
            val decoded = jwt.decodeJws()
            assertNull(decoded.header["x5c"])
            assertFalse("d" in decoded.header["jwk"]!!.jsonObject)
            assertEquals("dedicated-metadata", decoded.header["kid"]?.jsonPrimitive?.content)
            assertEquals(unsigned, JsonObject(decoded.payload.filterKeys { it !in setOf("iss", "sub", "iat") }))
        }
        val wallet = Issuer2WalletFlowDriver(client)
        val offer = client.createCredentialOffer(Issuer2RequestExamples.PROFILE_PRE_AUTHORIZED_OFFER_BY_REFERENCE)
        val token = wallet.exchangePreAuthorizedCode(wallet.resolve(offer), txCode = null).access_token
        assertTrue(tokenKey.verifyJws(token).isSuccess)
        assertTrue(key.getPublicKey().verifyJws(token).isFailure)
        val jwks = client.get("$OPENID4VCI_PREFIX/jwks").body<JsonObject>()["keys"]!!.jsonArray
        assertFalse(jwks.any { it.jsonObject["kid"]?.jsonPrimitive?.content == "dedicated-metadata" })
        val oauthJwt = client.assertSignedAuthorizationServerMetadata()
        assertTrue(key.getPublicKey().verifyJws(oauthJwt).isSuccess)
        assertTrue(tokenKey.verifyJws(oauthJwt).isFailure)
        assertEquals("dedicated-metadata", oauthJwt.decodeJws().header["kid"]?.jsonPrimitive?.content)
        assertNull(oauthJwt.decodeJws().header["x5c"])
        assertFalse("d" in oauthJwt.decodeJws().header.getValue("jwk").jsonObject)
    }

    @Test
    fun referencedSigningKeyIsWiredThroughIssuerModule() = testApplication {
        val fixture = MetadataCertificateFixture()
        val key = fixture.crypto2SigningKey()
        var resolutions = 0
        val references = fixture.config().certificateChainPem.indices.map { "store.certificate-$it" }
        val certificateResolutions = mutableListOf<String>()
        installIssuer2WithConfigFiles(
            signedMetadata = MetadataSigningMethod.KeyReference("metadata-key", references),
            metadataSigningKeyResolver = MetadataSigningKeyReferenceResolver {
                assertEquals("metadata-key", it)
                resolutions++
                ResolvedMetadataSigningKey(key)
            },
            metadataSigningCertificateResolver = MetadataSigningCertificateReferenceResolver {
                certificateResolutions.add(it)
                fixture.config().certificateChainPem[references.indexOf(it)]
            },
        )
        val client = apiClient()
        repeat(2) {
            val response = client.get("/.well-known/openid-credential-issuer/openid4vci") { header(HttpHeaders.Accept, "application/jwt") }
            assertEquals(HttpStatusCode.OK, response.status)
            val jwt = response.bodyAsText()
            assertTrue(MetadataCertificateFixture.verifies(jwt, fixture.leaf))
            assertNotNull(jwt.decodeJws().header["x5c"])
            val oauthJwt = client.assertSignedAuthorizationServerMetadata()
            assertTrue(MetadataCertificateFixture.verifies(oauthJwt, fixture.leaf))
            assertEquals(jwt.decodeJws().header["x5c"], oauthJwt.decodeJws().header["x5c"])
        }
        assertEquals(1, resolutions)
        assertEquals(references, certificateResolutions)
    }

    @Test
    fun referencedKeyWithoutCertificatesSignsOAuthMetadataOnRestrictedSurface() = testApplication {
        val fixture = MetadataCertificateFixture()
        val key = fixture.crypto2SigningKey()
        var resolutions = 0
        installIssuer2WithConfigFiles(
            surfaces = Issuer2RouteSurface.preAuthorizedCodeOnly,
            signedMetadata = MetadataSigningMethod.KeyReference("metadata-key"),
            metadataSigningKeyResolver = MetadataSigningKeyReferenceResolver {
                resolutions++
                ResolvedMetadataSigningKey(key)
            },
        )
        val client = apiClient()
        repeat(2) {
            val jwt = client.assertSignedAuthorizationServerMetadata()
            assertTrue(MetadataCertificateFixture.verifies(jwt, fixture.leaf))
            assertNotNull(jwt.decodeJws().header["jwk"])
            assertNull(jwt.decodeJws().header["x5c"])
        }
        assertEquals(1, resolutions)
        assertEquals(HttpStatusCode.NotFound, client.get("$OPENID4VCI_PREFIX/authorize").status)
    }

    @Test
    fun runtimeSigningFailureDoesNotReturnUnsignedOAuthMetadata() = testApplication {
        val fixture = MetadataCertificateFixture()
        val key = fixture.crypto2SigningKey()
        var failSigning = false
        val remote = object : Key by key {
            override val capabilities = key.capabilities.copy(
                digestSigner = null,
                signer = Signer { data, algorithm ->
                    check(!failSigning) { "Synthetic metadata signer unavailable" }
                    requireNotNull(key.capabilities.signer).sign(data, algorithm)
                },
            )
        }
        installIssuer2WithConfigFiles(
            signedMetadata = MetadataSigningMethod.KeyReference("metadata-key"),
            metadataSigningKeyResolver = MetadataSigningKeyReferenceResolver { ResolvedMetadataSigningKey(remote) },
        )
        val client = apiClient()
        assertTrue(MetadataCertificateFixture.verifies(client.assertSignedAuthorizationServerMetadata(), fixture.leaf))
        failSigning = true
        val response = client.get(AUTHORIZATION_SERVER_METADATA_PATH)
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertFalse(response.bodyAsText().contains("signed_metadata"))
        assertEquals(HttpStatusCode.OK, client.get(JWT_VC_ISSUER_METADATA_PATH).status)
    }

    @Test
    fun missingReferencedKeyFailsApplicationInitialization() = testApplication {
        installIssuer2WithConfigFiles(
            signedMetadata = MetadataSigningMethod.KeyReference("missing"),
            metadataSigningKeyResolver = MetadataSigningKeyReferenceResolver { null },
        )
        val error = assertFails { startApplication() }
        assertTrue(generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("signing key is unavailable") })
    }

    @Test
    fun expiredMetadataCertificateFailsApplicationInitialization() = testApplication {
        val fixture = MetadataCertificateFixture(notAfter = java.time.Instant.now().minusSeconds(1))
        installIssuer2WithConfigFiles(signedMetadata = fixture.config())
        val error = assertFails { startApplication() }
        assertTrue(generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("expired") })
    }

    @Test
    fun referenceWithoutResolverFailsApplicationInitialization() = testApplication {
        installIssuer2WithConfigFiles(signedMetadata = MetadataSigningMethod.KeyReference("unavailable"))
        val error = assertFails { startApplication() }
        assertTrue(generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("metadata signing key resolver") })
    }

    @Test
    fun invalidDedicatedJwkFailsStartupInsteadOfFallingBack() = testApplication {
        installIssuer2WithConfigFiles(signedMetadata = MetadataSigningMethod.StaticJwk(JWKKey.generate(KeyType.secp256r1).getPublicKey().exportJWKObject()))
        val error = assertFails { startApplication() }
        assertTrue(generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("Invalid signedMetadata configuration") })
    }

    @Test
    fun invalidCertificateConfigurationFailsApplicationStartup() = testApplication {
        val fixture = MetadataCertificateFixture()
        installIssuer2WithConfigFiles(signedMetadata = fixture.config(privateKey = MetadataCertificateFixture.generateKey()))
        val error = assertFails { startApplication() }
        assertTrue(generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("Invalid signedMetadata configuration") })
    }

    @Test
    fun shouldServeJwtVcIssuerMetadataFromSpecWellKnownPathOnly() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()

        val authorizationServerMetadata = client
            .get(AUTHORIZATION_SERVER_METADATA_PATH)
            .body<AuthorizationServerMetadata>()
        val jwtVcIssuerMetadataRaw = client.get(JWT_VC_ISSUER_METADATA_PATH)
        assertEquals(HttpStatusCode.OK, jwtVcIssuerMetadataRaw.status)
        val jwtVcIssuerMetadata = jwtVcIssuerMetadataRaw.body<JWTVCIssuerMetadata>()

        assertEquals(authorizationServerMetadata.issuer, jwtVcIssuerMetadata.issuer)
        assertEquals(authorizationServerMetadata.jwksUri, jwtVcIssuerMetadata.jwksUri)
        assertNull(jwtVcIssuerMetadata.jwks)

        assertEquals(HttpStatusCode.NotFound, client.get(NESTED_JWT_VC_ISSUER_METADATA_PATH).status)
    }

    private val allowedMdocAgeOverClaims = setOf(
        "age_over_16",
        "age_over_18",
        "age_over_21",
        "age_over_65",
    )

    private fun assertCredentialClaimsMetadata(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        credentialIssuerMetadata.credentialConfigurationsSupported.forEach { (configurationId, configuration) ->
            val claims = assertNotNull(
                configuration.credentialMetadata?.claims,
                "Expected claims for $configurationId",
            )
            assertTrue(claims.isNotEmpty(), "Expected non-empty claims for $configurationId")
            claims.forEach { claim ->
                assertTrue(claim.path.isNotEmpty(), "Expected claim path for $configurationId")
                assertNotNull(
                    claim.display?.firstOrNull()?.name?.takeIf { it.isNotBlank() },
                    "Expected claim display name for $configurationId path ${claim.path}",
                )
            }
            if (configuration.format == CredentialFormat.MSO_MDOC) {
                val ageOver = claims.mapNotNull { it.path.lastOrNull()?.jsonPrimitive?.content }.filter { it.startsWith("age_over_") }
                val unexpected = ageOver.filterNot { it in allowedMdocAgeOverClaims }
                assertTrue(
                    unexpected.isEmpty(),
                    "mdoc $configurationId advertised unexpected age_over claims: $unexpected",
                )
            }
        }
    }

    private fun assertCredentialCardDisplayMetadata(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        val expectedPrefix = "$ISSUER_AUTHORITY_BASE_URL/static/credential-cards/"
        credentialIssuerMetadata.credentialConfigurationsSupported.forEach { (configurationId, configuration) ->
            val display = assertNotNull(
                configuration.credentialMetadata?.display?.firstOrNull(),
                "Expected display metadata for $configurationId",
            )
            assertTrue(display.name.isNotBlank(), "Expected display name for $configurationId")
            val backgroundUri = assertNotNull(
                display.backgroundImage?.uri,
                "Expected background_image for $configurationId",
            )
            assertTrue(
                backgroundUri.startsWith(expectedPrefix) && backgroundUri.endsWith(".png"),
                "Expected rewritten card art URI for $configurationId, got $backgroundUri",
            )
            val logoUri = assertNotNull(display.logo?.uri, "Expected logo for $configurationId")
            assertEquals("$expectedPrefix$WALTID_MARK_FILE", logoUri)
        }
        val sdJwtPidDisplay = credentialIssuerMetadata.credentialConfigurationsSupported
            .getValue("urn:eudi:pid:1")
            .credentialMetadata
            ?.display
            ?.first()
        assertEquals(
            "$expectedPrefix$PID_SD_JWT_CARD_ART_FILE",
            sdJwtPidDisplay?.backgroundImage?.uri,
            "SD-JWT PID must use format-correct card art",
        )
    }

    private suspend fun assertCredentialCardArtIsServed(client: HttpClient) {
        listOf(PID_CARD_ART_FILE, PID_SD_JWT_CARD_ART_FILE, WALTID_MARK_FILE).forEach { fileName ->
            val response = client.get("/static/credential-cards/$fileName")
            assertEquals(HttpStatusCode.OK, response.status, "Expected $fileName to be served")
            assertTrue(response.readRawBytes().isNotEmpty(), "Expected $fileName to have content")
        }
    }

    private fun assertConfiguredCredentialScenariosAreAdvertised(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        assertEquals(
            Issuer2CredentialScenarios.requiredJwtAttestationConfigurationIds,
            credentialIssuerMetadata.credentialConfigurationsSupported.filterValues {
                it.proofTypesSupported?.get("jwt")?.keyAttestationsRequired != null
            }.keys,
            "Required JWT attestation must match the configured credential policies",
        )
        val configured = ConfigManager.getConfig<Issuer2MetadataConfig>().credentialConfigurations
        credentialIssuerMetadata.credentialConfigurationsSupported.forEach { (id, configuration) ->
            val expectedProofs = configured.getValue(id).jsonObject["proof_types_supported"]?.jsonObject
            configuration.proofTypesSupported.orEmpty().forEach { (type, proof) ->
                val expected = expectedProofs?.get(type)?.jsonObject?.get("key_attestations_required")
                val actual = proof.keyAttestationsRequired?.let {
                    json.encodeToJsonElement(KeyAttestationsRequired.serializer(), it)
                }
                assertEquals(expected, actual, "Expected configured key_attestations_required for $id $type proof")
            }
        }
        Issuer2CredentialScenarios.configured.forEach { scenario ->
            val configuration = assertNotNull(
                credentialIssuerMetadata.credentialConfigurationsSupported[scenario.credentialConfigurationId],
                "Expected metadata for configured issuer2 credential ${scenario.credentialConfigurationId}",
            )
            assertEquals(scenario.format, configuration.format.value)
        }
    }

    private fun assertCredentialEncryptionMetadata(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        val requestEncryption = assertNotNull(credentialIssuerMetadata.credentialRequestEncryption)
        assertEquals(CredentialEncryptionProfile.encValuesSupported, requestEncryption.encValuesSupported)
        assertFalse(requestEncryption.encryptionRequired)
        assertNull(requestEncryption.zipValuesSupported)

        val key = assertNotNull(requestEncryption.jwks["keys"]?.jsonArray?.singleOrNull()).jsonObject
        assertEquals(CredentialEncryptionProfile.KEY_TYPE_EC, key["kty"]?.jsonPrimitive?.content)
        assertEquals(CredentialEncryptionProfile.CURVE_P256, key["crv"]?.jsonPrimitive?.content)
        assertEquals(CredentialEncryptionProfile.ALG_ECDH_ES, key["alg"]?.jsonPrimitive?.content)
        assertEquals(CredentialEncryptionProfile.KEY_USE_ENC, key["use"]?.jsonPrimitive?.content)
        assertNotNull(key["kid"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() })
        assertNotNull(key["x"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() })
        assertNotNull(key["y"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() })
        assertNull(key["d"])

        val responseEncryption = assertNotNull(credentialIssuerMetadata.credentialResponseEncryption)
        assertEquals(CredentialEncryptionProfile.responseAlgValuesSupported, responseEncryption.algValuesSupported)
        assertEquals(CredentialEncryptionProfile.encValuesSupported, responseEncryption.encValuesSupported)
        assertFalse(responseEncryption.encryptionRequired)
        assertNull(responseEncryption.zipValuesSupported)
    }

    private suspend fun assertSelfHostedSdJwtVcTypeMetadata(
        client: HttpClient,
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        SD_JWT_CATALOG_CONFIG_IDS.forEach { credentialConfigurationId ->
            val configuration = assertNotNull(
                credentialIssuerMetadata.credentialConfigurationsSupported[credentialConfigurationId],
                "Expected credential configuration for $credentialConfigurationId",
            )
            val publishedVct = assertNotNull(configuration.vct)

            // The in-memory test server uses port 80; exercise a published HTTP VCT path on that server.
            // Identifier VCTs such as urn:eudi:pid:1 are not URLs, so only the well-known route applies.
            val metadataUrls = buildList {
                add("/.well-known/vct/$credentialConfigurationId")
                if (publishedVct.startsWith("http://") || publishedVct.startsWith("https://")) {
                    add(Url(publishedVct).encodedPath)
                }
            }
            metadataUrls.forEach { metadataUrl ->
                val vctTypeMetadataRaw = client.get(metadataUrl)
                assertEquals(HttpStatusCode.OK, vctTypeMetadataRaw.status, metadataUrl)
                val vctTypeMetadata = vctTypeMetadataRaw.body<SdJwtVcTypeMetadataDraft04>()
                assertEquals(publishedVct, vctTypeMetadata.vct)
                if (credentialConfigurationId == "sca_payment_card_sd_jwt") {
                    val configured = ConfigManager.getConfig<Issuer2MetadataConfig>()
                        .sdJwtVcTypeMetadataConfiguration.getValue(credentialConfigurationId)
                    assertEquals(configured.copy(vct = publishedVct), vctTypeMetadata)
                    val document = vctTypeMetadata.toJSON()
                    assertEquals("urn:eu:europa:ec:eudi:sua:sca", document["category"]?.jsonPrimitive?.content)
                    val payment = document.getValue("transaction_data_types").jsonObject.getValue("urn:eudi:sca:payment:1").jsonObject
                    assertPaymentClaimMetadata(payment.getValue("claims").jsonArray)
                    val actions = payment.getValue("ui_labels").jsonObject.getValue("affirmative_action_label").jsonArray
                    assertEquals(setOf("en", "de"), actions.map { it.jsonObject.getValue("lang").jsonPrimitive.content }.toSet())
                } else if (credentialConfigurationId == "urn:eudi:pid:1") {
                    val configured = ConfigManager.getConfig<Issuer2MetadataConfig>()
                        .sdJwtVcTypeMetadataConfiguration.getValue(credentialConfigurationId)
                    assertEquals(configured.copy(vct = publishedVct), vctTypeMetadata)
                } else {
                    assertEquals(credentialConfigurationId, vctTypeMetadata.name)
                    assertEquals("$credentialConfigurationId Verifiable Credential", vctTypeMetadata.description)
                }
            }
        }
    }

    private fun assertPaymentClaimMetadata(claims: JsonArray) {
        val expected = """
            transaction_id|3|Transaction ID|Transaktions-ID
            payee/name|1|Payee|Zahlungsempfänger
            payee/id|2|Payee ID|Empfänger-ID
            currency|1|Currency|Währung
            amount|1|Amount|Betrag
            date_time|3|Request started|Anfrage begonnen
            payee/logo|3|Payee logo|Empfängerlogo
            payee/website|3|Payee website|Empfängerwebsite
            pisp/legal_name|3|PISP legal name|PISP-Firmenname
            pisp/brand_name|3|PISP brand|PISP-Marke
            pisp/domain_name|3|PISP domain|PISP-Domain
            amount_estimated|3|Estimated amount|Geschätzter Betrag
            amount_earmarked|3|Amount earmarked|Betrag vorgemerkt
            sct_inst|3|Instant credit transfer requested|Echtzeitüberweisung angefordert
            execution_date|2|Execution date and time|Ausführungszeitpunkt
            recurrence/start_date|2|First payment|Erste Zahlung
            recurrence/end_date|2|Last payment|Letzte Zahlung
            recurrence/number|2|Number of payments|Anzahl der Zahlungen
            recurrence/frequency|2|Payment frequency|Zahlungshäufigkeit
            recurrence/mit_options/amount_variable|2|Variable amount|Variabler Betrag
            recurrence/mit_options/min_amount|2|Minimum payment amount|Mindestzahlungsbetrag
            recurrence/mit_options/max_amount|2|Maximum payment amount|Höchstzahlungsbetrag
            recurrence/mit_options/total_amount|2|Total payment amount|Gesamtzahlungsbetrag
            recurrence/mit_options/initial_amount|2|Initial payment amount|Anfänglicher Zahlungsbetrag
            recurrence/mit_options/initial_amount_number|2|Number of initial payments|Anzahl der anfänglichen Zahlungen
            recurrence/mit_options/apr|2|Annual percentage rate|Jährlicher Prozentsatz
        """.trimIndent().lines().toSet()
        val actual = claims.map { entry ->
            val claim = entry.jsonObject
            val labels = claim.getValue("display").jsonArray.associate {
                it.jsonObject.getValue("locale").jsonPrimitive.content to it.jsonObject.getValue("label").jsonPrimitive.content
            }
            assertEquals(setOf("en", "de"), labels.keys)
            val path = claim.getValue("path").jsonArray.joinToString("/") { it.jsonPrimitive.content }
            "$path|${claim.getValue("visualisation").jsonPrimitive.content}|${labels.getValue("en")}|${labels.getValue("de")}"
        }
        assertEquals(expected.size, actual.size)
        assertEquals(expected, actual.toSet())
    }

    private fun assertSdJwtCatalogConfigurations(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        SD_JWT_CATALOG_CONFIG_IDS.forEach { credentialConfigurationId ->
            val configuration = assertNotNull(
                credentialIssuerMetadata.credentialConfigurationsSupported[credentialConfigurationId],
                "Expected credential configuration for $credentialConfigurationId",
            )
            assertEquals(CredentialFormat.SD_JWT_VC.value, configuration.format.value)
            assertEquals(
                setOf(SigningAlgId.Jose("ES256")),
                configuration.credentialSigningAlgValuesSupported,
            )
            val paymentDemo = credentialConfigurationId == "sca_payment_card_sd_jwt"
            assertEquals(
                if (paymentDemo) setOf(CryptographicBindingMethod.Jwk, CryptographicBindingMethod.DidJwk) else JWT_PROOF_BINDING_METHODS,
                configuration.cryptographicBindingMethodsSupported,
            )
            assertEquals(credentialConfigurationId, configuration.scope)
            val expectedVct = if (credentialConfigurationId in IDENTIFIER_VCTS) {
                credentialConfigurationId
            } else {
                "$ISSUER_BASE_URL/$credentialConfigurationId"
            }
            assertEquals(expectedVct, configuration.vct)
            assertEquals(
                if (paymentDemo) setOf("ES256") else JWT_PROOF_SIGNING_ALGORITHMS,
                assertNotNull(configuration.proofTypesSupported?.get(ProofType.JWT.value)).proofSigningAlgValuesSupported,
            )
        }
    }

    private fun assertJwtVcJsonConfiguration(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        val openBadgeConfiguration = assertNotNull(
            credentialIssuerMetadata.credentialConfigurationsSupported[OPEN_BADGE_CONFIG_ID],
            "Expected credential configuration for $OPEN_BADGE_CONFIG_ID",
        )
        assertEquals(CredentialFormat.JWT_VC_JSON.value, openBadgeConfiguration.format.value)
        assertEquals(
            setOf(SigningAlgId.Jose("ES256")),
            openBadgeConfiguration.credentialSigningAlgValuesSupported,
        )
        assertEquals(
            JWT_PROOF_BINDING_METHODS - CryptographicBindingMethod.Jwk,
            openBadgeConfiguration.cryptographicBindingMethodsSupported,
        )
        assertEquals(
            setOf("VerifiableCredential", "OpenBadgeCredential"),
            openBadgeConfiguration.credentialDefinition?.type?.toSet(),
        )
        assertEquals(
            JWT_PROOF_SIGNING_ALGORITHMS,
            assertNotNull(openBadgeConfiguration.proofTypesSupported?.get(ProofType.JWT.value)).proofSigningAlgValuesSupported,
        )
        assertEquals(null, openBadgeConfiguration.proofTypesSupported?.get(ProofType.ATTESTATION.value))
    }

    private fun assertMdocConfiguration(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        MDOC_CATALOG_CONFIG_IDS.forEach { (credentialConfigurationId, doctype) ->
            val mdocConfiguration = assertNotNull(
                credentialIssuerMetadata.credentialConfigurationsSupported[credentialConfigurationId],
                "Expected credential configuration for $credentialConfigurationId",
            )
            assertEquals(CredentialFormat.MSO_MDOC.value, mdocConfiguration.format.value)
            assertEquals(
                setOf(SigningAlgId.CoseValue(-7), SigningAlgId.CoseValue(-9)),
                mdocConfiguration.credentialSigningAlgValuesSupported,
            )
            assertEquals(
                setOf(CryptographicBindingMethod.CoseKey),
                mdocConfiguration.cryptographicBindingMethodsSupported,
            )
            assertEquals(doctype, mdocConfiguration.doctype)
            assertEquals(credentialConfigurationId, mdocConfiguration.scope)
            assertEquals(
                JWT_PROOF_SIGNING_ALGORITHMS,
                assertNotNull(mdocConfiguration.proofTypesSupported?.get(ProofType.JWT.value)).proofSigningAlgValuesSupported,
            )
        }
    }

    private fun assertSdJwtVcConfiguration(
        credentialIssuerMetadata: CredentialIssuerMetadata,
    ) {
        val sdJwtConfiguration = assertNotNull(
            credentialIssuerMetadata.credentialConfigurationsSupported[SD_JWT_INTERNAL_CONFIG_ID],
            "Expected credential configuration for $SD_JWT_INTERNAL_CONFIG_ID",
        )
        assertEquals(CredentialFormat.SD_JWT_VC.value, sdJwtConfiguration.format.value)
        assertEquals(
            setOf(SigningAlgId.Jose("ES256")),
            sdJwtConfiguration.credentialSigningAlgValuesSupported,
        )
        assertEquals(JWT_PROOF_BINDING_METHODS, sdJwtConfiguration.cryptographicBindingMethodsSupported)
        assertEquals(SD_JWT_INTERNAL_CONFIG_ID, sdJwtConfiguration.scope)
        assertEquals(INTERNAL_SD_JWT_VCT, sdJwtConfiguration.vct)
        assertEquals(
            JWT_PROOF_SIGNING_ALGORITHMS,
            assertNotNull(sdJwtConfiguration.proofTypesSupported?.get(ProofType.JWT.value)).proofSigningAlgValuesSupported,
        )
    }

    private suspend fun HttpClient.assertSignedAuthorizationServerMetadata(): String {
        val response = get(AUTHORIZATION_SERVER_METADATA_PATH)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
        val metadata = response.body<JsonObject>()
        val jwt = metadata.getValue("signed_metadata").jsonPrimitive.content
        val decoded = jwt.decodeJws()
        assertEquals("JWT", decoded.header["typ"]?.jsonPrimitive?.content)
        assertEquals("ES256", decoded.header["alg"]?.jsonPrimitive?.content)
        assertEquals(ISSUER_BASE_URL, decoded.payload["iss"]?.jsonPrimitive?.content)
        assertEquals(metadata["issuer"], decoded.payload["iss"])
        assertFalse("signed_metadata" in decoded.payload)
        assertEquals(JsonObject(metadata - "signed_metadata"), JsonObject(decoded.payload - setOf("iss", "iat")))
        val issuedAt = assertNotNull(decoded.payload["iat"]?.jsonPrimitive?.content?.toLongOrNull())
        assertTrue(kotlin.math.abs(java.time.Instant.now().epochSecond - issuedAt) < 60)
        return jwt
    }

    private fun ApplicationTestBuilder.installIssuer2WithConfigFiles(
        surfaces: Set<Issuer2RouteSurface>? = null,
        signedMetadata: MetadataSigningMethod? = null,
        metadataSigningKeyResolver: MetadataSigningKeyReferenceResolver? = null,
        metadataSigningCertificateResolver: MetadataSigningCertificateReferenceResolver? = null,
        metadataConfigFile: Path? = null,
    ) {
        loadIssuer2ConfigFiles(signedMetadata, metadataConfigFile)
        application {
            install(ServerContentNegotiation) {
                json(json)
            }
            configureStatusPages()
            runBlocking { issuer2AuthenticationPluginAmendment() }
            AuthenticationServiceModule.run { enable() }
            if (surfaces == null && metadataSigningKeyResolver == null && metadataSigningCertificateResolver == null) {
                issuer2Module(withPlugins = true)
            } else {
                configurePlugins()
                val module = Issuer2Module.load(
                    metadataSigningKeyResolver = metadataSigningKeyResolver,
                    metadataSigningCertificateResolver = metadataSigningCertificateResolver,
                )
                routing { module.openId4VciController.register(this, surfaces ?: Issuer2RouteSurface.all) }
            }
        }
    }

    private fun ApplicationTestBuilder.apiClient() = createClient {
        followRedirects = false
        install(ClientContentNegotiation) {
            json(json)
        }
    }

    private fun loadIssuer2ConfigFiles(signedMetadata: MetadataSigningMethod? = null, metadataConfigFile: Path? = null) {
        ConfigManager.preclear()
        FeatureManager.preclear()
        registerIssuer2ConfigDecoders()
        configFiles.forEach { (id, _) -> System.clearProperty("config.file.$id") }

        val configDir = issuer2ConfigDir()
        configFiles.forEach { (id, type) ->
            val path = if (id == "issuer-service") {
                Files.createTempFile(temporaryDirectory, "issuer-service-", ".conf").also {
                    val signingBlock = signedMetadata?.let { method ->
                        "signedMetadata = " + Json.encodeToString(SignedMetadataConfig.serializer(), SignedMetadataConfig(method))
                    }.orEmpty()
                    val baseline = requireNotNull(javaClass.getResource("/metadata/issuer-service.conf")).readText()
                    Files.writeString(it, baseline + "\nbaseUrl = \"http://localhost\"\n" + signingBlock)
                }
            } else if (id == "credential-issuer-metadata" && metadataConfigFile != null) {
                metadataConfigFile
            } else configDir.resolve("$id.conf")
            System.setProperty("config.file.$id", path.toString())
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

    private companion object {
        const val OPENID4VCI_PREFIX = "/openid4vci"

        /**
         * Taken from the config files this test loads rather than hardcoded: the deployed port is owned by
         * `web.conf`/`issuer-service.conf`, and pinning it here only produced a test failure the next time it
         * changed.
         */
        val ISSUER_AUTHORITY_BASE_URL: String
            get() = ConfigManager.getConfig<Issuer2ServiceConfig>().baseUrl.trimEnd('/')
        val ISSUER_BASE_URL: String get() = "$ISSUER_AUTHORITY_BASE_URL$OPENID4VCI_PREFIX"
        const val AUTHORIZATION_SERVER_METADATA_PATH = "/.well-known/oauth-authorization-server/openid4vci"
        const val JWT_VC_ISSUER_METADATA_PATH = "/.well-known/jwt-vc-issuer/openid4vci"
        const val NESTED_JWT_VC_ISSUER_METADATA_PATH = "$OPENID4VCI_PREFIX/.well-known/jwt-vc-issuer"
        const val OPEN_BADGE_CONFIG_ID = "OpenBadgeCredential_jwt_vc_json"
        const val PID_CARD_ART_FILE = "pid-mdoc.png"
        const val PID_SD_JWT_CARD_ART_FILE = "pid-sd-jwt.png"
        const val WALTID_MARK_FILE = "waltid-mark.png"
        const val SD_JWT_INTERNAL_CONFIG_ID = "identity_credential"
        val INTERNAL_SD_JWT_VCT: String get() = "$ISSUER_BASE_URL/$SD_JWT_INTERNAL_CONFIG_ID"

        val MDOC_CATALOG_CONFIG_IDS = listOf(
            "org.iso.18013.5.1.mDL" to "org.iso.18013.5.1.mDL",
            "org.iso.23220.photoid.1" to "org.iso.23220.photoid.1",
            "eu.europa.ec.eudi.pid.1" to "eu.europa.ec.eudi.pid.1",
            "eu.europa.ec.av.1" to "eu.europa.ec.av.1",
            "sca_payment_card_mso_mdoc" to "eu.europa.ec.eudi.sca.payment_card.1",
            "emvco_dpc_mso_mdoc" to "org.emvco.dpc.1",
        )

        val SD_JWT_CATALOG_CONFIG_IDS = listOf(
            "sca_payment_card_sd_jwt",
            "urn:eu.europa.ec.eudi:cor:1",
            "urn:eudi:ehic:1",
            "urn:eudi:pid:1",
            SD_JWT_INTERNAL_CONFIG_ID,
        )

        val IDENTIFIER_VCTS = setOf(
            "urn:eu.europa.ec.eudi:cor:1",
            "urn:eudi:ehic:1",
            "urn:eudi:pid:1",
        )

        val JWT_PROOF_BINDING_METHODS = setOf(
            CryptographicBindingMethod.Jwk,
            CryptographicBindingMethod.DidKey,
            CryptographicBindingMethod.DidWeb,
            CryptographicBindingMethod.DidJwk,
            CryptographicBindingMethod.DidEbsi,
        )

        val JWT_PROOF_SIGNING_ALGORITHMS = setOf("ES256", "EdDSA")

        val configFiles: List<Pair<String, KClass<out WaltConfig>>> = listOf(
            "issuer-service" to Issuer2ServiceConfig::class,
            "authentication-service" to AuthenticationServiceConfig::class,
            "credential-issuer-metadata" to Issuer2MetadataConfig::class,
            "issuer2-profiles" to Issuer2ProfilesConfig::class,
        )
    }
}
