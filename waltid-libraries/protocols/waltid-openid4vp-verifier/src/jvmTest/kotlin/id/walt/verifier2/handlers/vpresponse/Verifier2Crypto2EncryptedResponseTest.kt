@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.verifier2.handlers.vpresponse

import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.hpke.Hpke
import id.walt.crypto2.jose.CompactJwe
import id.walt.crypto2.jose.JweContentEncryption
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.iso18013.annexc.AnnexCEncryptedResponse
import id.walt.iso18013.annexc.AnnexCEncryptedResponseData
import id.walt.iso18013.annexc.AnnexCTranscriptBuilder
import id.walt.mdoc.objects.dcapi.DCAPIEncryptionInfo
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.DcApiAnnexCFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreator
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.CleartextDirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.DcApiJsonDirectPostResponse
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.EncryptedResponseStringDirectPostResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

class Verifier2Crypto2EncryptedResponseTest {
    private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    private suspend fun encryptedSession() =
        VerificationSessionCreator.createVerificationSession(
            setup = CrossDeviceFlowSetup(
                core = GeneralFlowConfig(
                    dcqlQuery = DcqlQuery(
                        credentials = listOf(
                            CredentialQuery(
                                id = "pid",
                                format = CredentialFormat.DC_SD_JWT,
                                meta = NoMeta,
                            )
                        )
                    ),
                    encryptedResponse = true,
                )
            ),
            clientId = "verifier",
            urlPrefix = "https://verifier.example/session",
            urlHost = "openid4vp://authorize",
        )

    private suspend fun Verification2Session.encryptedResponse(json: JsonObject): EncryptedResponseStringDirectPostResponse {
        val jwk = requireNotNull(authorizationRequest.clientMetadata?.jwks).keys.single()
        val key = JWKKey.importJWK(jwk.toString()).getOrThrow()
        return EncryptedResponseStringDirectPostResponse(key.encryptJwe(json.toString().encodeToByteArray(), "A128GCM"))
    }

    @Test
    fun `encrypted wallet errors are acknowledged with either session key`() = runTest {
        for (legacy in listOf(false, true)) {
            val session = encryptedSession()
            val state = requireNotNull(session.authorizationRequest.state)
            val response = session.encryptedResponse(buildJsonObject {
                put("error", "access_denied")
                put("error_description", "Declined")
                put("state", state)
            })
            val events = mutableListOf<SessionEvent>()
            val result = Verifier2VPDirectPostHandler.handleDirectPost(
                verificationSession = session,
                responseData = response,
                ephemeralDecryptionKey = if (legacy) assertNotNull(session.ephemeralDecryptionKey) else null,
                crypto2EphemeralDecryptionKey = if (legacy) null else assertNotNull(session.crypto2EphemeralDecryptionKey),
                updateSessionCallback = { current, event, block ->
                    events += event
                    current.block()
                },
                failSessionCallback = { _, _, _ -> fail("Unexpected presentation validation") },
            )
            assertEquals("acknowledged", result["status"])
            assertEquals(listOf(SessionEvent.wallet_error_response_received), events)
            assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
            val failure = assertIs<SessionFailure.WalletErrorResponse>(session.failure)
            assertEquals("access_denied", failure.error)
            assertEquals("Declined", failure.errorDescription)
            assertEquals(state, failure.state)
        }
    }

    @Test
    fun `combined encrypted presentations still validate the enclosed ID token`() = runTest {
        val original = encryptedSession()
        val session = original.copy(authorizationRequest = original.authorizationRequest.copy(
            responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid",
            idTokenType = "subject_signed",
        ))
        val response = session.encryptedResponse(buildJsonObject {
            put("vp_token", buildJsonObject {})
            put("id_token", "malformed")
            put("state", session.authorizationRequest.state)
        })
        assertEquals("{}" to session.authorizationRequest.state, Verifier2VPDirectPostHandler.parseResponseBody(
            session.authorizationRequest.responseMode, response, session, session.ephemeralDecryptionKey,
        ))
        assertEquals("malformed", Verifier2VPDirectPostHandler.extractIdToken(response, session, session.ephemeralDecryptionKey))
        val rejection = assertFailsWith<Verifier2VPDirectPostHandler.PresentationRejectionException> {
            Verifier2VPDirectPostHandler.handleDirectPost(
                verificationSession = session,
                responseData = response,
                updateSessionCallback = { current, _, block -> current.block() },
                failSessionCallback = { _, _, _ -> },
            )
        }
        assertContains(requireNotNull(rejection.message), "id_token is not a valid JWS")
    }

    @Test
    fun `encrypted response key survives serialized session restart`() = runTest {
        val session = encryptedSession()
        assertEquals(OpenID4VPResponseMode.DIRECT_POST_JWT, session.authorizationRequest.responseMode)
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.parseResponseBody(
                session.authorizationRequest.responseMode,
                CleartextDirectPostResponse("{}", requireNotNull(session.authorizationRequest.state)),
                session,
                session.ephemeralDecryptionKey,
            )
        }
        assertNotNull(session.ephemeralDecryptionKey)
        assertNotNull(session.crypto2EphemeralDecryptionKey)
        val publicJwk = assertNotNull(session.authorizationRequest.clientMetadata?.jwks).keys.single()
        val plaintext = buildJsonObject {
            put("vp_token", buildJsonObject { })
            put("state", session.authorizationRequest.state)
        }.toString().encodeToByteArray()
        val encrypted = CompactJwe.encrypt(
            plaintext = plaintext,
            recipientPublicKey = EncodedKey.Jwk(
                data = BinaryData(Json.encodeToString(publicJwk).encodeToByteArray()),
                privateMaterial = false,
            ),
            contentEncryption = JweContentEncryption.A256GCM,
            protectedHeader = buildJsonObject { put("kid", requireNotNull(publicJwk["kid"])) },
        )

        val persistedKey = assertNotNull(session.crypto2EphemeralDecryptionKey)
        val serializedSession = Json.encodeToString(session)
        val restoredSession = Json.decodeFromString<Verification2Session>(serializedSession)
        assertNull(restoredSession.crypto2EphemeralDecryptionKey)
        assertEquals(false, serializedSession.contains("crypto2EphemeralDecryptionKey"))
        val decrypted = Verifier2VPDirectPostHandler.decryptDirectPostJwe(
            compactJwe = encrypted,
            legacyKey = restoredSession.ephemeralDecryptionKey,
            crypto2StoredKey = persistedKey,
        )

        assertEquals(plaintext.decodeToString(), decrypted.decodeToString())
        val legacyDecrypted = Verifier2VPDirectPostHandler.decryptDirectPostJwe(
            compactJwe = encrypted,
            legacyKey = assertNotNull(session.ephemeralDecryptionKey),
            crypto2StoredKey = null,
        )
        assertEquals(plaintext.decodeToString(), legacyDecrypted.decodeToString())

        val missingKid = CompactJwe.encrypt(
            plaintext = plaintext,
            recipientPublicKey = EncodedKey.Jwk(
                BinaryData(Json.encodeToString(publicJwk).encodeToByteArray()),
                privateMaterial = false,
            ),
            contentEncryption = JweContentEncryption.A128GCM,
        )
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.decryptDirectPostJwe(missingKid, null, persistedKey)
        }
        val wrongKid = CompactJwe.encrypt(
            plaintext = plaintext,
            recipientPublicKey = EncodedKey.Jwk(
                BinaryData(Json.encodeToString(publicJwk).encodeToByteArray()),
                privateMaterial = false,
            ),
            contentEncryption = JweContentEncryption.A128GCM,
            protectedHeader = buildJsonObject { put("kid", "wrong") },
        )
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.decryptDirectPostJwe(wrongKid, null, persistedKey)
        }
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.decryptDirectPostJwe(
                replaceContentEncryption(encrypted, "A192GCM"),
                null,
                persistedKey,
            )
        }
    }

    @Test
    fun `Annex C HPKE key survives persisted session restart with legacy fallback`() = runTest {
        val origin = "https://verifier.example"
        val session = VerificationSessionCreator.createVerificationSession(
            setup = DcApiAnnexCFlowSetup(
                coreFlow = GeneralFlowConfig(
                    requestedElements = mapOf(
                        "org.iso.18013.5.1.mDL" to mapOf(
                            "org.iso.18013.5.1" to listOf("family_name")
                        )
                    ),
                ),
                expectedOrigins = listOf(origin),
            ),
            clientId = null,
            urlPrefix = null,
            urlHost = origin,
        )
        val persistedKey = assertNotNull(session.crypto2EphemeralDecryptionKey)
        val restoredKey = crypto2Runtime.restore(StoredKeyCodec.decodeFromString(persistedKey))
        assertEquals(KeySpec.Ec(EcCurve.P256), restoredKey.spec)
        assertEquals(setOf(KeyUsage.KEY_AGREEMENT), restoredKey.usages)
        assertNotNull(session.ephemeralDecryptionKey)
        val publicJwk = restoredKey.capabilities.publicKeyExporter?.exportPublicKey() as EncodedKey.Jwk
        val encryptionInfoB64 = session.data?.jsonObject
            ?.get("data")?.jsonObject
            ?.get("encryptionInfo")?.jsonPrimitive?.content
            ?: error("Missing Annex C encryption info")
        val encryptionInfo = coseCompliantCbor.decodeFromByteArray(
            DCAPIEncryptionInfo.serializer(),
            Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(encryptionInfoB64),
        )
        assertEquals(publicJwk.toCoseKey(), encryptionInfo.encryptionParameters.recipientPublicKey)

        val plaintext = "persisted-annex-c-device-response".encodeToByteArray()
        val sealed = Hpke.sealBase(
            recipientPublicKey = publicJwk,
            plaintext = plaintext,
            info = AnnexCTranscriptBuilder.computeHpkeInfo(encryptionInfoB64, origin),
        )
        val encryptedResponseB64 = coseCompliantCbor.encodeToByteArray(
            AnnexCEncryptedResponse.serializer(),
            AnnexCEncryptedResponse(
                type = "dcapi",
                response = AnnexCEncryptedResponseData(
                    enc = sealed.encapsulatedKey.toByteArray(),
                    cipherText = sealed.ciphertext.toByteArray(),
                ),
            ),
        ).encodeToBase64Url()
        val serializedSession = Json.encodeToString(session)
        val restoredSession = Json.decodeFromString<Verification2Session>(serializedSession)
        assertNull(restoredSession.crypto2EphemeralDecryptionKey)
        assertTrue(!serializedSession.contains("crypto2EphemeralDecryptionKey"))

        assertContentEquals(
            plaintext,
            Verifier2VPDirectPostHandler.decryptAnnexCResponse(
                encryptedResponseB64,
                encryptionInfoB64,
                origin,
                restoredSession.ephemeralDecryptionKey,
                persistedKey,
            ),
        )
        assertContentEquals(
            plaintext,
            Verifier2VPDirectPostHandler.decryptAnnexCResponse(
                encryptedResponseB64,
                encryptionInfoB64,
                origin,
                assertNotNull(session.ephemeralDecryptionKey),
                null,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.decryptAnnexCResponse(
                encryptedResponseB64,
                encryptionInfoB64,
                origin,
                assertNotNull(session.ephemeralDecryptionKey),
                "not-a-stored-key",
            )
        }

        suspend fun encryptedDeviceResponse(version: String, status: UInt): String {
            val encoded = coseCompliantCbor.encodeToByteArray(
                DeviceResponse.serializer(),
                DeviceResponse(version = version, documents = null, status = status),
            )
            val encrypted = Hpke.sealBase(
                publicJwk,
                encoded,
                AnnexCTranscriptBuilder.computeHpkeInfo(encryptionInfoB64, origin),
            )
            return coseCompliantCbor.encodeToByteArray(
                AnnexCEncryptedResponse.serializer(),
                AnnexCEncryptedResponse(
                    type = "dcapi",
                    response = AnnexCEncryptedResponseData(
                        enc = encrypted.encapsulatedKey.toByteArray(),
                        cipherText = encrypted.ciphertext.toByteArray(),
                    ),
                ),
            ).encodeToBase64Url()
        }
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.parseResponseBody(
                session.authorizationRequest.responseMode,
                DcApiJsonDirectPostResponse(
                    buildJsonObject { put("response", encryptedDeviceResponse("1.0", 1u)) }
                ),
                session,
                session.ephemeralDecryptionKey,
                persistedKey,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Verifier2VPDirectPostHandler.parseResponseBody(
                session.authorizationRequest.responseMode,
                DcApiJsonDirectPostResponse(
                    buildJsonObject { put("response", encryptedDeviceResponse("2.0", 0u)) }
                ),
                session,
                session.ephemeralDecryptionKey,
                persistedKey,
            )
        }
    }

    private fun replaceContentEncryption(jwe: String, encryption: String): String {
        val parts = jwe.split('.').toMutableList()
        val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        val header = Json.parseToJsonElement(base64Url.decode(parts[0]).decodeToString()).jsonObject
        parts[0] = base64Url.encode(
            Json.encodeToString(JsonObject(header + ("enc" to JsonPrimitive(encryption)))).encodeToByteArray()
        )
        return parts.joinToString(".")
    }
}
