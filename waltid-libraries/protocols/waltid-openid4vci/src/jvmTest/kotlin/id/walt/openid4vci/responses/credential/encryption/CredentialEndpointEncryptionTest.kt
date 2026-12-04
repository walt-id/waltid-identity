package id.walt.openid4vci.responses.credential.encryption

import id.walt.crypto.keys.JwkKeyMeta
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.JweUtils
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.createTestConfig
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.requests.credential.CredentialRequestResult
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import id.walt.openid4vci.deferred.DeferredCredentialRequest
import id.walt.openid4vci.requests.credential.encryption.CredentialRequestDecryptor
import id.walt.openid4vci.requests.credential.encryption.CredentialResponseEncryptionParameters
import id.walt.openid4vci.requests.credential.encryption.JweCredentialRequestDecryptor
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.openid4vci.responses.credential.CredentialResponseResult
import id.walt.openid4vci.responses.credential.CredentialResponseBody
import id.walt.openid4vci.responses.credential.IssuedCredential
import id.walt.openid4vci.responses.credential.toJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CredentialEndpointEncryptionTest {

    @Test
    fun `plaintext credential request rejects credential response encryption`() = runBlocking {
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val provider = buildOAuth2Provider(createTestConfig())

        val result = provider.createCredentialRequest(
            parameters = mapOf(
                "credential_configuration_id" to listOf("test-credential"),
                "credential_response_encryption" to listOf(responseEncryptionRequest(walletKey).toString()),
            ),
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(result is CredentialRequestResult.Failure)
        assertEquals(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, result.error.error)
        assertEquals(
            "credential_response_encryption requires an encrypted Credential Request",
            result.error.description,
        )
    }

    @Test
    fun `encrypted credential request receives encrypted credential response`() = runBlocking {
        val issuerKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("issuer-key"))
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val provider = buildOAuth2Provider(
            createTestConfig(
                credentialRequestDecryptor = JweCredentialRequestDecryptor(issuerKey.exportJWK()),
            )
        )

        val credentialRequestJwe = encryptCredentialRequest(
            payload = buildJsonObject {
                put("credential_configuration_id", "test-credential")
                put("credential_response_encryption", responseEncryptionRequest(walletKey))
            },
            issuerKey = issuerKey,
        )

        val requestResult = provider.createCredentialRequest(
            encryptedCredentialRequest = credentialRequestJwe,
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(requestResult is CredentialRequestResult.Success)
        assertNotNull(requestResult.request.credentialResponseEncryption)

        val response = CredentialResponse(
            credentials = listOf(
                IssuedCredential(JsonPrimitive("issued-credential")),
            ),
        )
        val http = provider.writeCredentialResponse(requestResult.request, response)

        assertEquals(200, http.status)
        assertEquals("no-store", http.headers["Cache-Control"])
        assertTrue(http.body is CredentialResponseBody.EncryptedJwt)
        assertEquals(CredentialEncryptionProfile.MEDIA_TYPE_JWT, http.contentType)

        val encryptedJwt = assertNotNull(http.encryptedJwt)
        val parts = JweUtils.parseJWE(encryptedJwt, walletKey.exportJWK())
        assertEquals(CredentialEncryptionProfile.ALG_ECDH_ES, parts.header["alg"]?.jsonPrimitive?.contentOrNull)
        assertEquals(CredentialEncryptionProfile.ENC_A128GCM, parts.header["enc"]?.jsonPrimitive?.contentOrNull)
        assertEquals(walletKey.getKeyId(), parts.header["kid"]?.jsonPrimitive?.contentOrNull)
        assertEquals(response.toJsonObject(), parts.payload)

        val unavailable = buildOAuth2Provider(createTestConfig().copy(
            credentialResponseEncryptor = CredentialResponseEncryptor { _, _ -> error("test encryption diagnostic") },
        ))
        val immediate = unavailable.writeCredentialResponse(requestResult.request, response)
        assertEquals(CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS, immediate.payload.getValue("error").jsonPrimitive.content)
        val deferred = assertIs<CredentialResponseResult.Failure>(unavailable.createDeferredCredentialResponse(
            DeferredCredentialRequest("pending", requestResult.request.credentialResponseEncryption),
            CredentialResponse(transactionId = "pending", interval = 30),
        ))
        assertEquals(CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS, deferred.error.error)
        val expected = Regex("""Credential response encryption failed \(errorId=[0-9a-f-]{36}\)""")
        assertTrue(expected.matches(immediate.payload.getValue("error_description").jsonPrimitive.content))
        assertTrue(expected.matches(deferred.error.description.orEmpty()))
    }

    @Test
    fun `encrypted credential request accepts response encryption JWK without kid`() = runBlocking {
        val issuerKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("issuer-key"))
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val provider = buildOAuth2Provider(
            createTestConfig(
                credentialRequestDecryptor = JweCredentialRequestDecryptor(issuerKey.exportJWK()),
            )
        )

        val credentialRequestJwe = encryptCredentialRequest(
            payload = buildJsonObject {
                put("credential_configuration_id", "test-credential")
                put("credential_response_encryption", responseEncryptionRequest(walletKey, includeKid = false))
            },
            issuerKey = issuerKey,
        )

        val requestResult = provider.createCredentialRequest(
            encryptedCredentialRequest = credentialRequestJwe,
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(requestResult is CredentialRequestResult.Success)
        assertNull(requestResult.request.credentialResponseEncryption?.jwk?.get("kid"))
        assertEquals(CredentialEncryptionProfile.ALG_ECDH_ES, requestResult.request.credentialResponseEncryption?.alg)
    }

    @Test
    fun `encrypted credential request rejects unsupported response encryption alg`() = runBlocking {
        val issuerKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("issuer-key"))
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val provider = buildOAuth2Provider(
            createTestConfig(
                credentialRequestDecryptor = JweCredentialRequestDecryptor(issuerKey.exportJWK()),
            )
        )

        val credentialRequestJwe = encryptCredentialRequest(
            payload = buildJsonObject {
                put("credential_configuration_id", "test-credential")
                put(
                    "credential_response_encryption",
                    responseEncryptionRequest(
                        walletKey = walletKey,
                        includeKid = false,
                        alg = "UNSUPPORTED_ALG",
                    ),
                )
            },
            issuerKey = issuerKey,
        )

        val requestResult = provider.createCredentialRequest(
            encryptedCredentialRequest = credentialRequestJwe,
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(requestResult is CredentialRequestResult.Failure)
        assertEquals(CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS, requestResult.error.error)
        assertEquals(
            "credential_response_encryption.jwk.alg must be ${CredentialEncryptionProfile.ALG_ECDH_ES}",
            requestResult.error.description,
        )
    }

    @Test
    fun `encrypted credential response omits kid when wallet JWK has no kid`() = runBlocking {
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val walletJwkWithoutKid = encryptionPublicJwk(walletKey, includeKid = false)
        val encryption = CredentialResponseEncryptionParameters(
            jwk = walletJwkWithoutKid,
            enc = CredentialEncryptionProfile.ENC_A128GCM,
        )
        val payload = buildJsonObject {
            put("credentials", JsonPrimitive("issued-credential"))
        }

        val encryptedJwt = JweCredentialResponseEncryptor.encrypt(payload, encryption)
        val parts = JweUtils.parseJWE(encryptedJwt, walletKey.exportJWK())

        assertNull(parts.header["kid"])
        assertEquals(payload, parts.payload)
    }

    @Test
    fun `request decryption propagates cancellation`() = runBlocking {
        val cancellation = CancellationException("request cancelled")
        val provider = buildOAuth2Provider(createTestConfig(
            credentialRequestDecryptor = CredentialRequestDecryptor { throw cancellation },
        ))

        val thrown = assertFailsWith<CancellationException> {
            provider.createCredentialRequest("test-encrypted-request", DefaultSession(subject = "subject"))
        }
        assertSame(cancellation, thrown)
    }

    @Test
    fun `a decryptor dependency failure has a safe correlated description`() = runBlocking {
        val provider = buildOAuth2Provider(createTestConfig(
            credentialRequestDecryptor = CredentialRequestDecryptor {
                throw IllegalArgumentException("test decryptor diagnostic")
            },
        ))
        val result = provider.createCredentialRequest("test-encrypted-request", DefaultSession(subject = "subject"))
        val failure = assertIs<CredentialRequestResult.Failure>(result)
        assertEquals(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, failure.error.error)
        val description = failure.error.description.orEmpty()
        assertTrue(description.matches(Regex("""Credential request could not be decrypted \(errorId=[0-9a-f-]{36}\)""")), description)
    }

    @Test
    fun `encrypted credential request fails when request decryptor is not configured`() = runBlocking {
        val provider = buildOAuth2Provider(createTestConfig())

        val requestResult = provider.createCredentialRequest(
            encryptedCredentialRequest = "encrypted-request",
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(requestResult is CredentialRequestResult.Failure)
        assertEquals(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, requestResult.error.error)
        assertEquals("credential request encryption is not supported", requestResult.error.description)
    }

    @Test
    fun `encrypted credential request without response encryption receives json response`() = runBlocking {
        val issuerKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("issuer-key"))
        val provider = buildOAuth2Provider(
            createTestConfig(
                credentialRequestDecryptor = JweCredentialRequestDecryptor(issuerKey.exportJWK()),
            )
        )

        val credentialRequestJwe = encryptCredentialRequest(
            payload = buildJsonObject {
                put("credential_configuration_id", "test-credential")
            },
            issuerKey = issuerKey,
        )

        val requestResult = provider.createCredentialRequest(
            encryptedCredentialRequest = credentialRequestJwe,
            session = DefaultSession(subject = "subject"),
        )

        assertTrue(requestResult is CredentialRequestResult.Success)

        val response = CredentialResponse(
            credentials = listOf(
                IssuedCredential(JsonPrimitive("issued-credential")),
            ),
        )
        val http = provider.writeCredentialResponse(requestResult.request, response)

        assertEquals(200, http.status)
        assertEquals("no-store", http.headers["Cache-Control"])
        assertTrue(http.body is CredentialResponseBody.Json)
        assertEquals(response.toJsonObject(), JsonObject(http.payload))
    }

    @Test
    fun `deferred endpoint decrypts polls and encrypts pending and issued responses`() = runBlocking {
        val issuerKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("issuer-key"))
        val walletKey = JWKKey.generate(KeyType.secp256r1, JwkKeyMeta("wallet-key"))
        val provider = buildOAuth2Provider(createTestConfig(
            credentialRequestDecryptor = JweCredentialRequestDecryptor(issuerKey.exportJWK()),
            accessTokenVerifier = object : id.walt.openid4vci.tokens.access.AccessTokenVerifier {
                override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?) = buildJsonObject { put("sub", "offer") }
            },
        ))
        val context = id.walt.openid4vci.tokens.access.ProtectedResourceAccessTokenContext(
            id.walt.openid4vci.tokens.access.AccessTokenAuthorization(id.walt.openid4vci.tokens.access.AccessTokenAuthorizationScheme.BEARER, "token"),
            expectedIssuer = "https://issuer.example",
        )
        val encrypted = encryptCredentialRequest(buildJsonObject {
            put("transaction_id", "transaction")
            put("credential_response_encryption", responseEncryptionRequest(walletKey))
        }, issuerKey)
        val request = kotlin.test.assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.Success>(provider.createDeferredCredentialRequest(encrypted, context)).request
        for (response in listOf(CredentialResponse(transactionId = "transaction", interval = 30), CredentialResponse(credentials = listOf(IssuedCredential(JsonPrimitive("issued")))))) {
            val http = provider.writeDeferredCredentialResponse(request, response)
            assertEquals(if (response.transactionId == null) 200 else 202, http.status)
            assertEquals("no-store", http.headers["Cache-Control"])
            val jwt = kotlin.test.assertIs<CredentialResponseBody.EncryptedJwt>(http.body).value
            assertNotNull(jwt)
            assertEquals(response.toJsonObject(), JweUtils.parseJWE(jwt, walletKey.exportJWK()).payload)
        }
        kotlin.test.assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.Failure>(provider.createDeferredCredentialRequest(
            mapOf("transaction_id" to listOf("transaction"), "credential_response_encryption" to listOf(responseEncryptionRequest(walletKey).toString())), context,
        ))
    }

    private suspend fun encryptCredentialRequest(
        payload: JsonObject,
        issuerKey: JWKKey,
    ): String {
        val issuerPublicJwk = encryptionPublicJwk(issuerKey)
        return JweUtils.toJWE(
            payload = payload,
            jwk = issuerPublicJwk.toString(),
            alg = CredentialEncryptionProfile.ALG_ECDH_ES,
            enc = CredentialEncryptionProfile.ENC_A128GCM,
            headerParams = mapOf("kid" to JsonPrimitive(issuerKey.getKeyId())),
        )
    }

    private suspend fun responseEncryptionRequest(
        walletKey: JWKKey,
        includeKid: Boolean = true,
        alg: String = CredentialEncryptionProfile.ALG_ECDH_ES,
    ): JsonObject =
        buildJsonObject {
            put("jwk", encryptionPublicJwk(walletKey, includeKid = includeKid, alg = alg))
            put("enc", CredentialEncryptionProfile.ENC_A128GCM)
        }

    private suspend fun encryptionPublicJwk(
        key: Key,
        includeKid: Boolean = true,
        alg: String = CredentialEncryptionProfile.ALG_ECDH_ES,
    ): JsonObject =
        JsonObject(
            key.getPublicKey().exportJWKObject().toMutableMap().apply {
                if (includeKid) {
                    put("kid", JsonPrimitive(key.getKeyId()))
                } else {
                    remove("kid")
                }
                put("use", JsonPrimitive(CredentialEncryptionProfile.KEY_USE_ENC))
                put("alg", JsonPrimitive(alg))
            }
        )
}
